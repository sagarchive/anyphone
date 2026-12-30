// mac/Sources/AnyPhone/App.swift
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
import AppKit
import ServiceManagement
import SwiftUI

enum Page: String, CaseIterable, Identifiable, Hashable {
    case phone, messages, calls, apps, widgets, notifications, photos, files, clipboard

    var id: Self { self }
    var title: String { rawValue.capitalized }

    var symbol: String {
        switch self {
        case .phone: "smartphone"
        case .messages: "message"
        case .calls: "phone"
        case .apps: "square.grid.2x2"
        case .widgets: "widget.small"
        case .notifications: "bell"
        case .photos: "photo"
        case .files: "folder"
        case .clipboard: "clipboard"
        }
    }
}

@main
struct AnyPhoneApp: App {
    @NSApplicationDelegateAdaptor private var delegate: Delegate

    var body: some Scene {
        MenuBarExtra {
            PanelView()
        } label: {
            MenuBarLabel()
        }
        .menuBarExtraStyle(.window)
        Settings { SettingsView() }.commands { PhoneCommands() }
    }
}

/// Everything the windows can do is in the menu bar too, with keys for what is used often.
private struct PhoneCommands: Commands {
    var body: some Commands {
        CommandGroup(replacing: .newItem) {
            Button("New Message") { Windows.place.isWriting = true; Windows.show(.messages) }.keyboardShortcut("n").disabled(!Model.shared.isConnected)
            Button("Send Files…") { Actions.chooseFiles() }.keyboardShortcut("o").disabled(!Model.shared.isConnected)
            Divider()
            Button("Add Phone…") { Windows.showPairing() }
        }
        CommandGroup(before: .sidebar) {
            ForEach(Array(Page.allCases.enumerated()), id: \.element) { i, p in
                Button(p.title) { Windows.show(p) }.keyboardShortcut(KeyEquivalent(Character("\(i + 1)")))
            }
            Divider()
        }
        CommandMenu("Phone") { PhoneMenu() }
    }
}

private struct PhoneMenu: View {
    private let model = Model.shared

    var body: some View {
        Group {
            Button("Show Screen") { model.mirror.start() }.keyboardShortcut("s", modifiers: [.command, .shift])
            Button("Show Camera") { model.camera.start() }.keyboardShortcut("c", modifiers: [.command, .shift])
            Button(model.second.state == .off ? "Use as Second Display" : "Stop Using as Second Display") { model.second.toggle() }.keyboardShortcut("d", modifiers: [.command, .shift])
            Button("Mouse and Keyboard…") { Windows.showBeside() }
            Divider()
            Button("Take Photo") { Capture.shared.toClipboard(.photo) }
            Button("Scan Page") { Capture.shared.toClipboard(.scan) }
            Button("Sketch") { Capture.shared.toClipboard(.sketch) }
            Divider()
            Button(model.isRinging ? "Stop Ringing" : "Find Phone") { model.toggleRing() }.keyboardShortcut("f", modifiers: [.command, .shift])
            Button("Lock Phone") { model.send(WireSettings(lock: true)) }
        }
        .disabled(!model.isConnected)
        Divider()
        ForEach(model.phones.filter { $0.link == .connected || $0.link == .parted }) { p in
            Button("\(p.link == .parted ? "Connect" : "Disconnect") \(p.name)") { model.part(p, p.link != .parted) }
        }
        if model.nearby.state == .off {
            Button("Connect Without Wi-Fi") { model.nearby.start() }.disabled(model.isConnected || model.phone.map(model.nearby.canReach) != true)
        } else {
            Button("Back to Wi-Fi") { model.nearby.stop() }
        }
    }
}

/// What more than one place starts.
@MainActor
enum Actions {
    static func chooseFiles() {
        let p = NSOpenPanel()
        (p.allowsMultipleSelection, p.canChooseDirectories, p.prompt) = (true, true, "Send")
        NSApp.activate()
        if p.runModal() == .OK { Model.shared.sendFiles(p.urls) }
    }
}

private struct MenuBarLabel: View {
    private let model = Model.shared
    @AppStorage("liveProgress") private var showsProgress = true

    var body: some View {
        let on = model.isConnected, note = showsProgress && on ? model.liveNote : nil
        HStack(spacing: 4) {
            Image(systemName: "smartphone")
            // The next step of a ride or a delivery, short as on a phone's own status bar.
            if let note { Text(note.prefix(12)).monospacedDigit() }
        }
        .opacity(on ? 1 : 0.45)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("AnyPhone, \(on ? "connected" : "not connected")\(note.map { ", " + $0 } ?? "")")
    }
}

@MainActor
final class Delegate: NSObject, NSApplicationDelegate {
    func applicationDidFinishLaunching(_ n: Notification) {
        Fonts.load()
        KeyUse.shared.start()
        #if SELFTEST
        SelfTest.run()
        #else
        Notifier.shared.start()
        Model.shared.start()
        Task { await Nearby.leave() }
        Capture.shared.start()
        // With nothing paired yet there is only one thing to do; show it.
        DispatchQueue.main.asyncAfter(deadline: .now() + 1) {
            if Model.shared.phones.isEmpty { Windows.showPairing() }
        }
        #endif
    }

    func applicationWillTerminate(_ n: Notification) { Model.shared.nearby.quit() }

    func applicationShouldHandleReopen(_ app: NSApplication, hasVisibleWindows: Bool) -> Bool {
        // A phone waiting for an answer comes first.
        if case .asking = Model.shared.pairing { Windows.showPairing() } else { Windows.show(.phone) }
        return true
    }

    /// Files dropped on the app's icon, or opened with it, go to the phone.
    func application(_ app: NSApplication, open urls: [URL]) { Model.shared.sendFiles(urls) }
}

/// Windows opened from code: from a notification, from the menu bar, or at the first start.
@MainActor
enum Windows {
    private static var main: NSWindow?
    private static var pairing: NSWindow?
    private static var setup: NSWindow?
    private static var beside: NSWindow?
    private static var closing: NSObjectProtocol?
    static let place = Place()

    @Observable final class Place {
        var page: Page? = .phone
        /// The conversation to show with the messages.
        var conversation: UInt64?
        /// The sheet for a new message is open.
        var isWriting = false
    }

    static func show(_ page: Page) {
        place.page = page
        if main == nil {
            main = window("AnyPhone", NSSize(width: 1080, height: 680), MainView(place: place), resizable: true)
            main?.contentMinSize = NSSize(width: 544, height: 440)
            // The page's own header takes the title's place, so no strip stays empty above it.
            main?.titlebarAppearsTransparent = true
            main?.titleVisibility = .hidden
            main?.setFrameAutosaveName("main")
        }
        bring(main)
    }

    static func showPairing() {
        if pairing == nil { pairing = window("Add Phone", NSSize(width: 420, height: 564), PairingView(), resizable: false) }
        // A new code would hang up on a phone that waits for an answer.
        if case .asking = Model.shared.pairing {} else { Model.shared.startPairing() }
        bring(pairing)
    }

    static func closePairing() { pairing?.close() }

    static func showSetup() {
        if setup == nil { setup = window("Set Up More", NSSize(width: 460, height: 460), SetupView(), resizable: false) }
        Model.shared.setup.begin()
        bring(setup)
    }

    static func closeSetup() { setup?.close() }

    static func showBeside() {
        if beside == nil { beside = window("Mouse and Keyboard", NSSize(width: 400, height: 560), BesideView(), resizable: false) }
        bring(beside)
    }

    static func window(_ title: String, _ size: NSSize, _ view: some View, resizable: Bool) -> NSWindow {
        let w = NSWindow(contentRect: NSRect(origin: .zero, size: size), styleMask: resizable ? [.titled, .closable, .miniaturizable, .resizable, .fullSizeContentView] : [.titled, .closable], backing: .buffered, defer: false)
        w.title = title
        w.isReleasedWhenClosed = false
        w.contentView = NSHostingView(rootView: view)
        w.backgroundColor = NSColor(Ink.surface)
        if !resizable { w.titlebarAppearsTransparent = true }
        w.center()
        return w
    }

    private static func bring(_ w: NSWindow?) {
        // With a window open this is an app like any other: menu bar, Dock, and the app switcher.
        NSApp.setActivationPolicy(.regular)
        w?.makeKeyAndOrderFront(nil)
        NSApp.activate()
        guard closing == nil else { return }
        closing = NotificationCenter.default.addObserver(forName: NSWindow.willCloseNotification, object: nil, queue: .main) { _ in
            // The window counts as visible until this call is over.
            DispatchQueue.main.async { MainActor.assumeIsolated {
                let ours = [main, pairing, setup, beside].contains { $0?.isVisible == true || $0?.isMiniaturized == true }
                if !ours { NSApp.setActivationPolicy(.accessory) }
            } }
        }
    }
}

struct SettingsView: View {
    @State private var atLogin = SMAppService.mainApp.status == .enabled
    @AppStorage("frontCamera") private var front = false
    @AppStorage("liveProgress") private var showsProgress = true
    @AppStorage("speakHere") private var speaksHere = true
    @AppStorage(NoteCard.setting) private var showsCard = true
    @State private var removing: Phone?
    @State private var muted = Notifier.shared.muted.sorted()
    private let model = Model.shared

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            row { Toggle("Open AnyPhone when you log in", isOn: $atLogin).toggleStyle(Switch()) }
                .onChange(of: atLogin) { _, on in
                    do {
                        if on { try SMAppService.mainApp.register() } else { try SMAppService.mainApp.unregister() }
                    } catch {
                        atLogin = SMAppService.mainApp.status == .enabled
                        model.problem = "macOS did not allow the change. Try System Settings, General, Login Items."
                    }
                }
            row { Toggle("Show live progress in the menu bar", isOn: $showsProgress).toggleStyle(Switch()) }
            row {
                VStack(alignment: .leading, spacing: 6) {
                    labelled("Show notifications") { Choice(title: "Show notifications", all: [("At the Notch", true), ("As Banners", false)], value: $showsCard).frame(width: 220) }
                    Text(showsCard ? "With the icon of their own app. Focus on this Mac does not silence them." : "By macOS, with AnyPhone's icon. Focus silences them.")
                        .font(.label).foregroundStyle(Ink.soft).fixedSize(horizontal: false, vertical: true)
                }
            }
            row {
                Toggle(isOn: Binding(get: { model.pages.isOn }, set: { model.pages.set($0) })) {
                    VStack(alignment: .leading, spacing: 2) {
                        Text("Offer this Mac's web page on the phone")
                        Text("AnyPhone asks your browser for the page in front. Private windows are never read. macOS asks once for each browser.")
                            .font(.label).foregroundStyle(Ink.soft).fixedSize(horizontal: false, vertical: true)
                    }
                }
                .toggleStyle(Switch())
            }
            if model.headset.isThere && model.isConnected && model.extras?.calls != true { row { calls } }
            if model.extras?.calls == true || model.usesHeadset {
                row { labelled("Talk, after answering here, on") { Choice(title: "Talk on", all: [("This Mac", true), ("Phone", false)], value: $speaksHere).frame(width: 180) } }
            }
            row { labelled("Phone camera") { Choice(title: "Phone camera", all: [("Back", false), ("Front", true)], value: $front).frame(width: 160) } }
            row { labelled("Mouse and keyboard") { Button("Choose Side…") { Windows.showBeside() }.buttonStyle(.quiet) } }
            if !muted.isEmpty {
                Heading("No notifications from").padding(.top, Space.page).padding(.bottom, Space.gap)
                Hairline()
                ForEach(muted, id: \.self) { app in
                    row { labelled(model.apps.first { $0.id == app }?.name ?? app) { Button("Turn On") { Notifier.shared.muted.remove(app); muted.removeAll { $0 == app } }.buttonStyle(.quiet) } }
                }
            }
            Heading("Phones").padding(.top, Space.page).padding(.bottom, Space.gap)
            Hairline()
            ForEach(model.phones) { p in
                row { labelled(p.name) { HStack(spacing: Space.gap) {
                    if p.link == .connected || p.link == .parted { Button(p.link == .parted ? "Connect" : "Disconnect") { model.part(p, p.link != .parted) }.buttonStyle(.quiet) }
                    Button("Remove…") { removing = p }.buttonStyle(.quiet)
                } } }
            }
            HStack(spacing: Space.gap) {
                Button { Windows.showPairing() } label: { Text("Add Phone…").frame(maxWidth: .infinity) }.buttonStyle(.solid)
                if model.isConnected && model.extras?.running != true { Button { Windows.showSetup() } label: { Text("Set Up More…").frame(maxWidth: .infinity) }.buttonStyle(.quiet) }
            }
            .padding(.top, Space.edge)
        }
        .padding(Space.page)
        .confirmationDialog("Remove \(removing?.name ?? "this phone")?", isPresented: Binding(get: { removing != nil }, set: { if !$0 { removing = nil } }), presenting: removing) { p in
            Button("Remove", role: .destructive) { model.forget(p) }
        } message: { _ in Text("It can no longer connect to this Mac until you pair again. Nothing on the phone is deleted.") }
        .frame(width: 440)
        .fixedSize(horizontal: false, vertical: true)
        .paper()
    }

    @ViewBuilder private var calls: some View {
        let headset = model.headset
        labelled("Calls through this Mac") {
            switch headset.pairing {
            case .compare(let n):
                Text(String(format: "%06d", n)).font(.name).monospacedDigit()
                Button("Same on Phone") { headset.answer(true) }.buttonStyle(.solid)
            case .waiting:
                Text("Tap Pair on the phone").font(.label).foregroundStyle(Ink.soft)
                Button("Cancel") { headset.stopPairing() }.buttonStyle(.quiet)
            case .no:
                if headset.canTalk { Text("Ready").font(.label).foregroundStyle(Ink.soft) } else { Button("Set Up") { headset.pair() }.buttonStyle(.quiet) }
            }
        }
    }

    private func row(@ViewBuilder _ content: () -> some View) -> some View {
        VStack(spacing: 0) {
            content().frame(maxWidth: .infinity, minHeight: 32, alignment: .leading).padding(.vertical, 6)
            Hairline()
        }
    }

    private func labelled(_ title: String, @ViewBuilder _ control: () -> some View) -> some View {
        HStack(spacing: Space.edge) { Text(title).lineLimit(1); Spacer(minLength: 0); control() }
    }
}
