// mac/Sources/AnyPhone/PanelView.swift
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
import SwiftUI

/// What opens from the menu bar: the phone, eight things to do with it, and the newest of what goes on.
struct PanelView: View {
    private let model = Model.shared
    @State private var isTarget = false
    /// Four tiles of 72 with their gaps, and 16 at each side.
    static let width: CGFloat = 344
    static let plan = Plan(["abcd", "efgh"])

    var body: some View {
        VStack(spacing: Space.edge) {
            if let n = Notice.current { n }
            if model.inUse != nil, let p = model.phone {
                PhoneModule(phone: p, isTarget: isTarget).frame(height: PhonePage.low)
                Board(plan: Self.plan, actions: PhoneActions.tiles(PhonePage.groups[0].names + PhonePage.groups[1].names))
                if !Feed.all.isEmpty { Feed(limit: 4, hasVolume: false) }
            } else if model.phones.isEmpty {
                empty
            } else {
                PhoneList()
            }
            footer
        }
        .padding(Space.edge)
        .frame(width: Self.width)
        .fixedSize(horizontal: false, vertical: true)
        .paper()
        .dropDestination(for: URL.self) { urls, _ in
            model.sendFiles(urls)
            return !urls.isEmpty
        } isTargeted: { isTarget = $0 }
    }

    private var empty: some View {
        VStack(spacing: 0) {
            Blank("No phone yet", "smartphone", "Add your Android phone. Its screen, messages, calls and files then appear here.")
            Button { Windows.showPairing() } label: { Text("Add Phone").font(.name).frame(maxWidth: .infinity, minHeight: 36) }
                .buttonStyle(Press(look: .solid, radius: Space.gap))
                .keyboardShortcut(.defaultAction)
        }
        .module()
        .fixedSize(horizontal: false, vertical: true)
    }

    private var footer: some View {
        HStack(spacing: Space.half) {
            Button("Open AnyPhone") { Windows.show(.phone) }.buttonStyle(.quiet)
            Spacer()
            if model.inUse != nil { SymbolButton("Add Phone", "plus") { Windows.showPairing() } }
            SettingsLink { Image(systemName: "gearshape").font(.symbol()).frame(width: 32, height: 32) }
                .buttonStyle(Press(look: .bare)).help("Settings").accessibilityLabel("Settings")
            SymbolButton("Quit AnyPhone", "power") { NSApp.terminate(nil) }.flush()
        }
    }
}

/// Everything a press can start, in one place for the panel, the window and the tests.
@MainActor
enum PhoneActions {
    /// The named ones, lettered in this order.
    static func tiles(_ names: [String]) -> [ModuleAction] {
        let all = all()
        return zip("abcdefgh", names).compactMap { c, n in
            all[n].map { ModuleAction(id: c, title: $0.title, symbol: $0.symbol, help: $0.help, hint: $0.hint ?? hints[n], isOn: $0.isOn, isLive: $0.isLive, isEnabled: $0.isEnabled, act: $0.act) }
        }
    }

    private static let hints = [
        "Display": "A second screen", "Camera": "See it on this Mac", "Mic": "Hear it on this Mac", "Beside": "Type on the phone",
        "Send": "Files to the phone", "Photo": "Take it, paste it here", "Scan": "Paper, made flat", "Sketch": "Draw it, paste it here",
        "Quiet": "No calls or alerts", "Torch": "The phone's light", "Lock": "Lock the screen",
    ]

    static func all() -> [String: ModuleAction] {
        let model = Model.shared, on = model.isConnected, s = model.phone?.status
        func one(_ title: String, _ symbol: String, _ help: String, isOn: Bool = false, isLive: Bool = false, _ act: @escaping () -> Void) -> ModuleAction {
            ModuleAction(id: " ", title: title, symbol: symbol, help: on ? help : "\(help). The phone is not reachable.", isOn: isOn && on, isLive: isLive && on, isEnabled: on, act: act)
        }
        let screen = model.shown.contains(1), camera = model.shown.contains(3), display = model.second.state != .off
        return [
            "Screen": one("Screen", "smartphone", "Show and use the phone's screen", isOn: screen, isLive: screen) { model.mirror.start() },
            "Display": one("Display", "rectangle.badge.plus", "Use the phone as a second display", isOn: display, isLive: display) { model.second.toggle() },
            "Camera": one("Camera", "camera", "Show the phone's camera", isOn: camera, isLive: camera) { model.camera.start() },
            "Mic": one("Mic", "mic", "Hear the phone's microphone", isOn: model.listening, isLive: model.listening) { model.toggleMicrophone() },
            "Beside": one("Keyboard", "keyboard", "Move this Mac's mouse and keyboard to the phone", isOn: model.beside.isOn) { Windows.showBeside() },
            "Find": one(model.isRinging ? "Stop" : "Find", "bell.and.waves.left.and.right", model.isRinging ? "Stop ringing" : "Let the phone ring", isOn: model.isRinging, isLive: model.isRinging) { model.toggleRing() },
            "Photo": one("Photo", "camera.viewfinder", "Take a photo with the phone, for the clipboard") { Capture.shared.toClipboard(.photo) },
            "Scan": one("Scan", "doc.viewfinder", "Scan a page with the phone, for the clipboard") { Capture.shared.toClipboard(.scan) },
            "Sketch": one("Sketch", "scribble", "Draw on the phone, for the clipboard") { Capture.shared.toClipboard(.sketch) },
            "Send": one("Send", "square.and.arrow.up", "Send files to the phone") { Actions.chooseFiles() },
            "Ringer": ringer(s?.ringer ?? .normal, one),
            "Quiet": one("Do Not Disturb", "moon", "Silence calls and notifications on the phone", isOn: s?.doNotDisturb == true) { model.send(WireSettings(doNotDisturb: s?.doNotDisturb != true)) },
            "Torch": one("Torch", "flashlight.on.fill", "Switch the phone's torch", isOn: model.torch) { model.torch.toggle(); model.send(WireSettings(torch: model.torch)) },
            "Lock": one("Lock", "lock", "Lock the phone") { model.send(WireSettings(lock: true)) },
        ]
    }

    /// Three choices, by name, with a mark at the one that holds: nobody has to press through them.
    private static func ringer(_ r: WireRinger, _ one: (String, String, String, Bool, Bool, @escaping () -> Void) -> ModuleAction) -> ModuleAction {
        let all: [(WireRinger, String, String)] = [(.normal, "Ring", "bell"), (.vibrate, "Vibrate", "iphone.radiowaves.left.and.right"), (.silent, "Silent", "bell.slash")]
        let now = all.first { $0.0 == r } ?? all[0]
        var a = one("Ringer", now.2, "How the phone tells of calls: ring, vibrate or silent", r != .normal, false) {
            let menu = NSMenu()
            for (kind, name, symbol) in all {
                let i = Choose(name, symbol) { Model.shared.send(WireSettings(ringer: kind)) }
                i.state = kind == r ? .on : .off
                menu.addItem(i)
            }
            menu.popUp(positioning: nil, at: NSEvent.mouseLocation, in: nil)
        }
        a.hint = "Now: \(now.1.lowercased())"
        return a
    }

    private final class Choose: NSMenuItem {
        private let act: () -> Void

        init(_ title: String, _ symbol: String, _ act: @escaping () -> Void) {
            self.act = act
            super.init(title: title, action: #selector(choose), keyEquivalent: "")
            image = NSImage(systemSymbolName: symbol, accessibilityDescription: nil)
            target = self
        }

        required init(coder: NSCoder) { fatalError("made in code only") }

        @objc private func choose() { act() }
    }
}
