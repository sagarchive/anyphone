// mac/Sources/AnyPhone/Notifier.swift
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
import AppKit
import UserNotifications
import os

/// The phone's notifications in Notification Center, with their buttons and quick reply.
@MainActor
final class Notifier: NSObject, UNUserNotificationCenterDelegate {
    static let shared = Notifier()
    private let log = Logger(subsystem: "app.anyphone.mac", category: "notifications")
    private static let copy = "copy-code", open = "open-file"
    private var categories: [String: UNNotificationCategory] = [:]
    /// Asking for the notification center outside an app bundle ends the process.
    private let center: UNUserNotificationCenter? = Bundle.main.bundleIdentifier == nil ? nil : .current()

    func start() {
        center?.delegate = self
        center?.requestAuthorization(options: [.alert, .sound]) { [log] allowed, error in
            log.notice("allowed: \(allowed) \(error?.localizedDescription ?? "", privacy: .public)")
            DispatchQueue.main.async { MainActor.assumeIsolated { self.check() } }
        }
        // Coming back from System Settings, most likely.
        NotificationCenter.default.addObserver(forName: NSApplication.didBecomeActiveNotification, object: nil, queue: .main) { _ in
            MainActor.assumeIsolated {
                self.check()
                Model.shared.nearby.look()
            }
        }
    }

    /// macOS takes every notification and shows none when it was told no, without an error.
    func check() {
        center?.getNotificationSettings { s in
            let off = s.authorizationStatus == .denied || (s.authorizationStatus == .authorized && s.alertStyle == .none)
            DispatchQueue.main.async { MainActor.assumeIsolated { Model.shared.areNotificationsOff = off } }
        }
    }

    static func openSettings() {
        guard let url = URL(string: "x-apple.systempreferences:com.apple.Notifications-Settings.extension?id=app.anyphone.mac") else { return }
        NSWorkspace.shared.open(url)
    }

    func isMuted(_ app: String) -> Bool { muted.contains(app) }

    var muted: Set<String> {
        get { Set(UserDefaults.standard.stringArray(forKey: "muted") ?? []) }
        set { UserDefaults.standard.set(newValue.sorted(), forKey: "muted") }
    }

    func show(_ n: WireNotification) {
        guard !isMuted(n.app) else { return }
        let age = Date.now.timeIntervalSince1970 - Double(n.whenMs) / 1000
        // With the icon of its own app; macOS keeps a copy in its list, without a second banner.
        let isShown = age <= 600 && NoteCard.shared.show(n)
        if isShown, !n.ongoing { NSSound(named: "Pop")?.play() }
        guard let center else { return }
        let c = UNMutableNotificationContent()
        c.title = n.title.isEmpty ? n.appName : n.title
        c.subtitle = n.title.isEmpty ? "" : n.appName
        c.body = n.text
        c.threadIdentifier = n.app
        c.sound = n.ongoing ? nil : .default
        c.categoryIdentifier = category(n, center)
        c.userInfo = ["key": n.key, "code": n.code ?? ""]
        // macOS puts the icon of the app that sends it on the left, which is always AnyPhone. The phone's app goes on
        // the other side, unless the message brings a picture of its own.
        attach(n.picture ?? Model.shared.iconFiles[n.app], to: c)
        // Older ones, sent again after a while apart, go to the list without a banner each.
        if age > 600 || isShown { (c.interruptionLevel, c.sound) = (.passive, nil) }
        let app = n.app
        center.add(UNNotificationRequest(identifier: n.key, content: c, trigger: nil)) { [log] error in
            log.notice("\(app, privacy: .public), \(Int(age)) s old: \(error?.localizedDescription ?? "shown", privacy: .public)")
        }
    }

    /// macOS wants every set of buttons announced beforehand; equal sets share one.
    private func category(_ n: WireNotification, _ center: UNUserNotificationCenter) -> String {
        var actions: [UNNotificationAction] = []
        if let code = n.code { actions.append(UNNotificationAction(identifier: Self.copy, title: "Copy \(code)")) }
        for (i, a) in n.actions.enumerated() where !a.title.isEmpty {
            actions.append(a.reply
                ? UNTextInputNotificationAction(identifier: "\(i)", title: a.title, textInputButtonTitle: "Send", textInputPlaceholder: "")
                : UNNotificationAction(identifier: "\(i)", title: a.title))
        }
        let id = actions.map { "\($0.identifier):\($0.title)" }.joined(separator: "|")
        if categories[id] == nil {
            categories[id] = UNNotificationCategory(identifier: id, actions: actions, intentIdentifiers: [], options: .customDismissAction)
            center.setNotificationCategories(Set(categories.values))
        }
        return id
    }

    private func attach(_ picture: Data?, to c: UNMutableNotificationContent) {
        guard let picture else { return }
        let file = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString + ".png")
        guard (try? picture.write(to: file)) != nil else { return }
        if let a = try? UNNotificationAttachment(identifier: "", url: file) { c.attachments = [a] }
    }

    func remove(_ key: String) {
        NoteCard.shared.gone(key)
        center?.removeDeliveredNotifications(withIdentifiers: [key])
    }

    /// Also missed calls and files: whatever came from this phone.
    func removeAll(_ keys: [String]) {
        keys.forEach(NoteCard.shared.gone)
        center?.removeAllDeliveredNotifications()
    }

    func received(_ d: WireFileDone) {
        let c = UNMutableNotificationContent()
        c.title = d.name
        c.body = "Received from your phone. Click to show it."
        c.userInfo = ["path": d.path]
        center?.add(UNNotificationRequest(identifier: d.path, content: c, trigger: nil))
    }

    func say(_ title: String, _ body: String) {
        let c = UNMutableNotificationContent()
        (c.title, c.body) = (title, body)
        center?.add(UNNotificationRequest(identifier: UUID().uuidString, content: c, trigger: nil))
    }

    func missed(_ call: WireCall) {
        let c = UNMutableNotificationContent()
        c.title = "Missed call"
        c.body = call.name.isEmpty ? call.number : call.name
        center?.add(UNNotificationRequest(identifier: UUID().uuidString, content: c, trigger: nil))
    }

    nonisolated func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent n: UNNotification) async -> UNNotificationPresentationOptions {
        [.banner, .list, .sound]
    }

    nonisolated func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive r: UNNotificationResponse) async {
        let info = r.notification.request.content.userInfo
        let key = info["key"] as? String ?? "", code = info["code"] as? String ?? "", path = info["path"] as? String
        let action = r.actionIdentifier, reply = (r as? UNTextInputNotificationResponse)?.userText
        await MainActor.run {
            let model = Model.shared
            if let path {
                NSWorkspace.shared.activateFileViewerSelecting([URL(filePath: path)])
            } else if action == Self.copy {
                model.clipboard.copy(ClipItem(text: code, image: nil, fromPhone: true))
            } else if let i = Int(action) {
                model.act(key, action: i, reply: reply)
            } else if action == UNNotificationDismissActionIdentifier {
                model.send(WireRemoved(key: key))
            } else if model.isConnected, model.notifications.contains(where: { $0.key == key }) {
                model.openOnPhone(key)
            } else {
                Windows.show(.notifications)
            }
        }
    }
}
