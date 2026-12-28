// mac/Sources/AnyPhone/WebPages.swift
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
import AppKit
import Observation

/// Going on with a web page on the other device. Off until the user turns it on.
@MainActor @Observable
final class WebPages {
    /// Browsers that tell their front page to other apps, after macOS asked the user.
    private static let browsers: [String: String] = {
        let chrome = "if mode of front window is \"incognito\" then return \"\"\nreturn (URL of active tab of front window) & linefeed & (title of active tab of front window)"
        let safari = "return (URL of front document) & linefeed & (name of front document)"
        return ["com.apple.Safari": safari, "com.google.Chrome": chrome, "com.microsoft.edgemac": chrome, "com.brave.Browser": chrome, "com.vivaldi.Vivaldi": chrome]
    }()

    /// Open on the phone right now.
    private(set) var onPhone: WirePage?
    private(set) var isOn = UserDefaults.standard.bool(forKey: "webPages")
    @ObservationIgnored private var told = ""
    @ObservationIgnored private var timer: Timer?
    @ObservationIgnored private var isAsking = false
    @ObservationIgnored private let queue = DispatchQueue(label: "browser", qos: .utility)

    func start() {
        NSWorkspace.shared.notificationCenter.addObserver(forName: NSWorkspace.didActivateApplicationNotification, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.frontChanged() }
        }
        frontChanged()
    }

    func set(_ on: Bool) {
        isOn = on
        UserDefaults.standard.set(on, forKey: "webPages")
        if on { frontChanged() } else { tell("", "") }
    }

    func take(_ p: WirePage) { onPhone = p.url.isEmpty ? nil : p }

    func phoneGone() { (onPhone, told) = (nil, "") }

    /// "wikipedia.org", what people recognise a page by when it has no title.
    static func site(_ p: WirePage) -> String { URL(string: p.url)?.host()?.replacingOccurrences(of: "www.", with: "") ?? p.url }

    private func frontChanged() {
        timer?.invalidate()
        timer = nil
        guard isOn, let id = NSWorkspace.shared.frontmostApplication?.bundleIdentifier else { return }
        // Not when AnyPhone itself is looked at: then the page behind it still counts.
        guard id != Bundle.main.bundleIdentifier else { return }
        guard let script = Self.browsers[id] else { return tell("", "") }
        let t = Timer(timeInterval: 2, repeats: true) { [weak self] _ in MainActor.assumeIsolated { self?.look(id, script) } }
        t.tolerance = 0.5
        RunLoop.main.add(t, forMode: .common)
        timer = t
        look(id, script)
    }

    private func look(_ id: String, _ script: String) {
        guard Model.shared.isConnected, !isAsking else { return }
        isAsking = true
        queue.async { [weak self] in
            var e: NSDictionary?
            let answer = NSAppleScript(source: "tell application id \"\(id)\"\nif (count of windows) is 0 then return \"\"\n\(script)\nend tell")?.executeAndReturnError(&e).stringValue ?? ""
            DispatchQueue.main.async {
                MainActor.assumeIsolated {
                    self?.isAsking = false
                    let parts = answer.split(separator: "\n", maxSplits: 1).map(String.init)
                    self?.tell(parts.first ?? "", parts.count > 1 ? parts[1] : "")
                }
            }
        }
    }

    private func tell(_ url: String, _ title: String) {
        let isWeb = url.hasPrefix("https://") || url.hasPrefix("http://"), url = isWeb ? url : ""
        guard url != told else { return }
        told = url
        Model.shared.send(WirePage(url: url, title: isWeb ? title : ""))
    }
}
