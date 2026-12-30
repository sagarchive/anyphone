// mac/Sources/AnyPhone/SelfTest.swift
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
#if SELFTEST
import AppKit
import SwiftUI

/// Runs the real app against a second engine that plays the phone, checks what arrives, and saves a
/// picture of every page. Only in builds made with -D SELFTEST: AnyPhone OUTPUT_FOLDER PICTURE.h264
@MainActor
enum SelfTest {
    private final class Seen: @unchecked Sendable {
        let lock = NSLock()
        var records: [any WireRecord] = []
        func add(_ r: any WireRecord) { lock.withLock { records.append(r) } }
        func take<T>(_: T.Type) -> T? {
            lock.withLock {
                guard let i = records.firstIndex(where: { $0 is T }) else { return nil }
                return records.remove(at: i) as? T
            }
        }
    }

    private static let out = URL(filePath: CommandLine.arguments[1])
    private static var failures = 0

    static func run() {
        // Lines must survive a crash.
        setvbuf(stdout, nil, _IOLBF, 0)
        Task {
            do { try await test() } catch { failures += 1; print("FAIL \(error)") }
            print(failures == 0 ? "ALL PASS" : "\(failures) FAILED")
            exit(failures == 0 ? 0 : 1)
        }
    }

    private static func check(_ what: String, seconds: Double = 10, _ ok: () -> Bool) async {
        let end = Date.now.addingTimeInterval(seconds)
        while !ok() {
            if Date.now > end { failures += 1; print("FAIL \(what)"); return }
            try? await Task.sleep(for: .milliseconds(20))
        }
        print("PASS \(what)")
    }

    private static func test() async throws {
        let model = Model.shared, seen = Seen(), pasteboard = NSPasteboard.general
        let home = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
        try FileManager.default.createDirectory(at: out, withIntermediateDirectories: true)
        for s in Page.allCases.map(\.symbol) + ["smartphone", "macwindow.on.rectangle", "mic", "mic.slash.fill", "speaker", "speaker.wave.3", "rectangle.badge.plus", "keyboard", "square.grid.3x3", "tray", "arrow.triangle.2.circlepath", "checkmark.circle", "exclamationmark.triangle", "speaker.wave.2", "music.note", "arrow.up.right", "backward.fill", "forward.fill", "play.fill", "pause.fill", "arrow.up.and.down.and.arrow.left.and.right", "rectangle.3.group", "clock", "delete.left", "minus", "plus", "checkmark", "xmark", "magnifyingglass", "chevron.left", "iphone.radiowaves.left.and.right", "moon", "message", "arrow.up", "arrow.down", "arrow.clockwise", "folder.fill", "doc", "exclamationmark.triangle.fill", "camera", "camera.viewfinder", "doc.viewfinder", "scribble", "safari", "bell.and.waves.left.and.right", "bell.slash", "gearshape", "bolt.fill", "lock", "phone.fill", "phone.down.fill", "phone.arrow.up.right", "phone.arrow.down.left", "flashlight.on.fill", "laptopcomputer", "square.and.pencil", "square.and.arrow.up", "photo", "person.fill", "exclamationmark.circle.fill"] {
            await check("symbol \(s)", seconds: 0) { NSImage(systemSymbolName: s, accessibilityDescription: nil) != nil }
        }
        await check("the app's own type is there", seconds: 0) { Fonts.load() }
        await plans()
        model.start(home: home.appending(path: "mac"), port: 47921)
        try await Task.sleep(for: .seconds(1))
        await nothingYet()
        let phone = try Engine(program: Bundle.main.url(forAuxiliaryExecutable: "anyphone-engine")!, arguments: [
            "--home", home.appending(path: "phone").path, "--downloads", home.appending(path: "phone-in").path, "--name", "Galaxy S24 Ultra",
        ], handlers: .init(record: { _, r in seen.add(r) }, live: { _, stream, unit, data in if stream == SecondDisplay.stream { display.take(unit, data) } }, stopped: {}))

        Windows.showPairing()
        model.send(WireStartPairing(addrs: ["127.0.0.1"]), to: 0)
        await check("a pairing code is shown") { if case .showing(_, let p, let d) = model.pairing { p.contains("127.0.0.1") && d.count == 8 } else { false } }
        try await saveWindow("1-pair-code", "Add Phone")
        guard case .showing(_, let page, let digits) = model.pairing, let at = URL(string: page)?.port else { return }
        phone.send(WireJoin(code: digits, near: ["127.0.0.1:\(at)"]), to: 0)
        await check("the Mac asks before pairing") { if case .asking("Galaxy S24 Ultra", _) = model.pairing { true } else { false } }
        try await saveWindow("2-pair-check", "Add Phone")
        model.answerPairing(true)
        await check("connected") { model.isConnected }
        guard model.isConnected else { print("  \(model.problem ?? "no reason given")"); return }
        try await saveWindow("2-paired", "Add Phone")
        Windows.closePairing()

        guard let paired = model.phone else { return }
        model.part(paired, true)
        await check("disconnected by hand") { model.phone?.link == .parted }
        try await Task.sleep(for: .seconds(1))
        await check("and it stays so", seconds: 0) { model.phone?.link == .parted }
        await check("only its name is left", seconds: 0) { model.inUse == nil && model.phones.count == 1 && model.notifications.isEmpty && model.conversations.isEmpty && model.calls.isEmpty && model.contacts.isEmpty }
        Windows.show(.messages)
        try await saveWindow("2-parted", "AnyPhone")
        try await save("2-parted-panel", PanelView(), 344, 300)
        model.part(paired, false)
        await check("Connect brings it back") { model.isConnected }
        try await secondPhone(phone, home)
        try await save("2-connected", PhoneModule(phone: model.phone ?? paired), 440, PhonePage.low)

        try await nothingThere()
        try sample(phone)
        await check("notifications arrive, newest first") { model.notifications.map(\.key) == ["a", "b", "c"] }
        await check("conversations arrive") { model.conversations.count == 3 && model.contacts.count == 3 }
        await check("numbers become names") { model.name("+44 7700 900111") == "Asha Patel" }
        await check("status arrives") { model.phone?.status?.battery == 82 }
        await check("music arrives") { model.playing?.title == "Morning Raga" }
        await check("icons are asked for") { seen.take(WireIconWanted.self) != nil }
        phone.send(WireNotification(key: "card", app: "chat", appName: "Chat", title: "Asha Patel", text: "Seen at the notch", whenMs: UInt64(Date.now.timeIntervalSince1970 * 1000)))
        await check("a notification appears at the notch, as its own app") { NoteCard.shared.note?.key == "card" && NSApp.windows.contains { $0.title == "Notification" && $0.isVisible } }
        phone.send(WireRemoved(key: "card"))
        await check("and leaves when it is dismissed on the phone") { !NSApp.windows.contains { $0.title == "Notification" && $0.isVisible } }
        let cases: [(String, [WireAction], String?)] = [("short", [WireAction(title: "Reply", reply: true)], nil), ("long", [WireAction(title: "Mark everything here as read")], nil), ("code", [], "482913")]
        for (name, actions, code) in cases {
            Measured.frames = [:]
            phone.send(WireNotification(key: name, app: "chat", appName: "Chat", title: "Asha Patel", text: "Shall we take the early train tomorrow, or the one at ten?", whenMs: UInt64(Date.now.timeIntervalSince1970 * 1000), actions: actions, code: code))
            await check("the \(name) button at the notch ends just before the cross") {
                guard let f = Measured.frames["note button"] else { return false }
                return f.width <= 150 && abs(f.maxX - (NoteCard.width - Space.edge - 32 - Space.gap)) < 1
            }
            try await saveWindow("note-\(name)", "Notification")
            print("  \(Measured.frames["note button"].map { "\($0)" } ?? "none")")
            phone.send(WireRemoved(key: name))
            await check("the \(name) one leaves") { !NSApp.windows.contains { $0.title == "Notification" && $0.isVisible } }
        }
        for (i, a) in [("chat", "bubble.left.fill"), ("bank", "building.columns.fill"), ("ride", "car.fill")].enumerated() { phone.send(WireAppIcon(app: a.0, png: tile(i + 3, .png, symbol: a.1))) }

        pasteboard.clearContents()
        pasteboard.setString("copied on the Mac", forType: .string)
        await check("copying on the Mac reaches the phone", seconds: 2) { seen.take(WireClipArrived.self).map { String(decoding: $0.data, as: UTF8.self) } == "copied on the Mac" }
        phone.send(WireClipChanged(format: 0, data: Data("copied on the phone".utf8)), to: 0)
        await check("copying on the phone reaches the Mac", seconds: 2) { pasteboard.string(forType: .string) == "copied on the phone" }
        pasteboard.clearContents()
        pasteboard.setString("hunter2", forType: .string)
        pasteboard.setString("", forType: .init("org.nspasteboard.ConcealedType"))
        try await Task.sleep(for: .milliseconds(700))
        await check("passwords stay on the Mac", seconds: 0) { seen.take(WireClipArrived.self) == nil && !model.clips.contains { $0.text == "hunter2" } }

        let file = home.appending(path: "holiday photo.jpg")
        try Data(count: 3_000_000).write(to: file)
        model.sendFiles([file])
        await check("a file reaches the phone") { seen.take(WireFileDone.self)?.error == nil && FileManager.default.fileExists(atPath: home.appending(path: "phone-in/holiday photo.jpg").path) }

        phone.send(WireExtras(running: true, trusted: true, calls: true, panes: true, android: 34, apk: "/data/app/base.apk"))
        await check("the phone's extras are known") { model.extras?.calls == true }
        phone.send(WireCall(id: "phone", appName: "Phone", number: "7700900111", state: .ringing, can: [.answer, .decline, .silence]))
        await check("an incoming call shows") { model.call != nil }
        try await saveWindow("3-call", "Call")
        NSApp.appearance = NSAppearance(named: .darkAqua)
        try await saveWindow("3-call-dark", "Call")
        NSApp.appearance = nil
        model.command(.answer)
        await check("answering reaches the phone") { seen.take(WireCallCommand.self)?.act == .answer }
        await check("a call answered here is spoken here") { seen.take(WireCallCommand.self)?.act == .speakOnMac }
        phone.send(WireCall(id: "phone", appName: "Phone", number: "7700900111", state: .active, sinceMs: UInt64(Date.now.timeIntervalSince1970 * 1000) - 65_000, can: [.hangUp, .mute, .speakOnMac]))
        phone.send(WireCallSound(onMac: true))
        phone.send(WireCall(id: "phone", appName: "Phone", number: "7700900111", state: .active, sinceMs: UInt64(Date.now.timeIntervalSince1970 * 1000) - 65_000, can: [.hangUp, .speakOnPhone]))
        await check("the voices are here") { model.speakingHere && model.call?.can.contains(.speakOnPhone) == true }
        try await saveWindow("3-call-here", "Call")
        try await save("3-call-under-pointer", CallView(place: .init(notch: CGSize(width: 208, height: 38)), isUnderPointer: true).environment(\.colorScheme, .dark), 500, 94)
        phone.send(WireCall(id: "phone", appName: "Phone", number: "7700900111", state: .ended))
        await check("the card goes away") { model.call == nil && !model.speakingHere }
        phone.send(WireCall(id: "0|chat|7|null|10", appName: "Chat", name: "Asha Patel", state: .ringing, can: [.answer, .decline]))
        await check("a call from another app shows whose it is") { model.call?.app == "chat" && model.icons["chat"] != nil }
        try await Task.sleep(for: .milliseconds(700))
        try await saveWindow("3-call-app", "Call")
        phone.send(WireCall(id: "0|chat|7|null|10", appName: "Chat", name: "Asha Patel", state: .ended))
        await check("and goes away as well") { model.call == nil }
        // Taken on the phone: whoever has it in the hand needs nothing in the notch.
        phone.send(WireCall(id: "phone", appName: "Phone", number: "7700900111", state: .ringing, can: [.answer, .decline, .silence]))
        await check("it rings here as well") { CallCard.shared.isShown }
        phone.send(WireCall(id: "phone", appName: "Phone", number: "7700900111", state: .active, sinceMs: 1, can: [.hangUp, .mute, .speakOnMac]))
        await check("a call taken on the phone leaves the notch") { model.call?.state == .active && !CallCard.shared.isShown }
        try await save("3-call-on-phone", CallsPage(), 400, 240)
        phone.send(WireCall(id: "0|chat|7|null|10", appName: "Chat", name: "Asha Patel", state: .ringing, can: [.answer, .decline]))
        await check("another one rings meanwhile") { model.call?.app == "chat" && CallCard.shared.isShown }
        phone.send(WireCall(id: "0|chat|7|null|10", appName: "Chat", name: "Asha Patel", state: .missed))
        await check("and leaves the first one alone") { model.call?.id == "phone" && !CallCard.shared.isShown }
        model.command(.speakOnMac)
        await check("fetched to the Mac it is in the notch") { CallCard.shared.isShown }
        // The Mac slept through the end of the call, and through the loss of the phone.
        phone.send(WireStreamStop(stream: 0))
        await check("what ended while the Mac slept is gone") { model.call == nil && !CallCard.shared.isShown }
        phone.send(WireExtras(running: true, trusted: true, calls: true, panes: true, android: 34, apk: "/data/app/base.apk"))
        while seen.take(WireCallCommand.self) != nil {}
        checkVoice()
        // Copied here, seen there: words, then a whole screen, during which this thread stays free.
        while seen.take(WireClipArrived.self) != nil {}
        pasteboard.clearContents()
        pasteboard.setString("copied \(getpid())", forType: .string)
        await check("copied words reach the phone") { seen.take(WireClipArrived.self).map { String(decoding: $0.data, as: UTF8.self) == "copied \(getpid())" } == true }
        let big = NSImage(size: NSSize(width: 1710, height: 1112), flipped: false) { r in
            NSGradient(starting: .orange, ending: .blue)?.draw(in: r, angle: 30)
            return true
        }
        pasteboard.clearContents()
        pasteboard.setData(big.tiffRepresentation, forType: .tiff)
        await check("a copied picture reaches the phone") { seen.take(WireClipArrived.self).map { $0.format == 1 && NSImage(data: $0.data) != nil } == true }
        model.camera.start()
        await check("the camera is asked for") { seen.take(WireCameraStart.self)?.height == 1080 }
        phone.send(WireStreamInfo(stream: 3, width: 1920, height: 1080, rotation: 90))
        await check("the camera window opens") { model.camera.isOpen }
        if let w = model.camera.window {
            try await saveWindow("6-camera", w.title)
            w.close()
        }
        await check("closing it stops the camera") { seen.take(WireStreamStop.self)?.stream == 3 }

        phone.send(WireApps(all: ["Calculator", "Calendar", "Camera", "Chat", "Clock", "Files", "Gallery", "Maps", "Music", "Notes", "Rides", "Settings"].map { WireApp(id: "app.\($0.lowercased())", name: $0) }))
        await check("the phone's apps are listed") { model.apps.count == 12 }
        let signs = ["Calculator": "plus.forwardslash.minus", "Calendar": "calendar", "Camera": "camera.fill", "Chat": "bubble.left.fill", "Clock": "clock.fill", "Files": "folder.fill", "Gallery": "photo.fill", "Maps": "map.fill", "Music": "music.note", "Notes": "note.text", "Rides": "car.fill", "Settings": "gearshape.fill"]
        for (i, a) in model.apps.enumerated() { phone.send(WireAppIcon(app: a.id, png: tile(i, .png, symbol: signs[a.name]))) }
        try await save("4-panel", PanelView(), 344, 680)
        Windows.place.conversation = 1
        try await save("5-conversation", MessagesPage(), 720, 560)
        for p in Page.allCases {
            Windows.show(p)
            if p == .photos || p == .files { try await answerListing(phone, seen) }
            try await Task.sleep(for: .milliseconds(700))
            try await saveWindow("5-\(p.rawValue)", "AnyPhone")
        }
        try await looks(phone, seen)
        try await newer(phone, seen)
        try await besideThePhone(phone, seen)
        await twoFingers()
        try await secondDisplay(phone, seen)
        try await mirror(phone, seen)
        model.toggleMicrophone()
        await check("the microphone is asked for") { seen.take(WireMicStart.self)?.sampleRate == 48000 }
        phone.sendLive(Data(count: 960), stream: 4, unit: .sound)
        model.toggleMicrophone()
        await check("and released again") { seen.take(WireStreamStop.self)?.stream == 4 }
        try await appWindow(phone, seen)
        try await measure("moving.h264")
        try await setupWindow()
        await browser(seen)
        // While it is still there: once it has left, nobody can tell it.
        model.send(WireUnpaired())
        await check("a phone can be told that it was removed") { seen.take(WireUnpaired.self) != nil }
        try await gone(phone)
        model.forget(model.phones[0])
        await check("a removed phone is gone") { model.phones.isEmpty }
    }

    /// One in use at a time: a new phone takes the place of the first, whose things go, and Connect swaps them back.
    private static func secondPhone(_ phone: Engine, _ home: URL) async throws {
        let model = Model.shared, one = model.phones[0].number
        phone.send(WireNotification(key: "one", app: "chat", appName: "Chat", title: "Asha Patel", text: "Lunch?", whenMs: 1))
        await check("the first phone's notification is here") { model.notifications.map(\.key) == ["one"] }
        let other = try Engine(program: Bundle.main.url(forAuxiliaryExecutable: "anyphone-engine")!, arguments: [
            "--home", home.appending(path: "other").path, "--downloads", home.appending(path: "other-in").path, "--name", "Pixel 9",
        ], handlers: .init(record: { _, _ in }, live: { _, _, _, _ in }, stopped: {}))
        model.send(WireStartPairing(addrs: ["127.0.0.1"]), to: 0)
        await check("a code for a second phone") { if case .showing = model.pairing { true } else { false } }
        guard case .showing(let code, _, _) = model.pairing else { return }
        other.send(WireJoin(code: code, near: []), to: 0)
        await check("it asks as well") { if case .asking("Pixel 9", _) = model.pairing { true } else { false } }
        model.answerPairing(true)
        await check("the new phone is in use, the first is disconnected") { model.isConnected && model.phone?.name == "Pixel 9" && model.phones.first { $0.number == one }?.link == .parted }
        await check("nothing of the first is left", seconds: 0) { model.notifications.isEmpty && model.joined == model.inUse }
        try await save("2-two-panel", PanelView(), 344, 560)
        guard let two = model.phone else { return }
        model.part(model.phones[0], false)
        await check("Connect swaps them") { model.isConnected && model.inUse == one && model.phones.first { $0.number == two.number }?.link == .parted }
        model.part(model.phones[0], true)
        await check("none is connected") { model.inUse == nil }
        try await saveWindow("2-two-parted", "AnyPhone")
        try await save("2-two-parted-panel", PanelView(), 344, 360)
        model.forget(two)
        await check("a disconnected phone can be removed") { model.phones.count == 1 }
        other.stop()
        model.part(model.phones[0], false)
        await check("and the first comes back") { model.isConnected && model.inUse == one }
    }

    /// What the phone's own screen would show of the second display.
    private static let display = Decoder()

    // MARK: - The three states of the design: ordinary, empty or wrong, and any size

    private static func nothingYet() async {
        Windows.show(.phone)
        try? await saveWindow("8-empty", "AnyPhone")
        try? await save("8-empty-panel", PanelView(), 344, 380)
    }

    private static func looks(_ phone: Engine, _ seen: Seen) async throws {
        let model = Model.shared
        guard let main = NSApp.windows.first(where: { $0.frameAutosaveName == "main" }) else { return }
        let usual = main.frame
        try await grid(main)
        for (name, width) in [("narrow", 544.0), ("wide", 1240.0)] {
            main.setContentSize(NSSize(width: width, height: 560))
            for p in [Page.phone, .messages, .calls, .notifications, .clipboard, .apps] {
                Windows.show(p)
                try await Task.sleep(for: .milliseconds(500))
                try await saveWindow("9-\(p.rawValue)-\(name)", "AnyPhone")
            }
            await check("the window can be \(name)", seconds: 1) { abs(main.contentLayoutRect.width - width) < 2 }
        }
        main.setFrame(usual, display: true)
        try await save("9-thread-narrow", MessagesPage(), 400, 480)
        model.problem = "This Mac's microphone could not be used, so the call stays on the phone."
        phone.send(WireStatus(battery: 12, signal: 3, network: .mobile5g))
        phone.send(WireSms(id: 9, thread: 1, with: ["+447700900111"], body: "On my way", whenMs: UInt64(Date.now.timeIntervalSince1970 * 1000), outgoing: true, state: .failed))
        await check("a low battery is told") { model.phone?.status?.battery == 12 }
        Windows.show(.phone)
        try await saveWindow("8-problem", "AnyPhone")
        try await save("8-problem-panel", PanelView(), 344, 700)
        try await save("8-not-sent", MessagesPage(), 720, 480)
        model.problem = nil
        phone.send(WireStatus(battery: 82, signal: 3, network: .wifi))
        NSApp.appearance = NSAppearance(named: .darkAqua)
        for p in [Page.phone, .messages, .calls, .notifications, .apps, .files] {
            Windows.show(p)
            try await Task.sleep(for: .milliseconds(400))
            try await saveWindow("a-dark-\(p.rawValue)", "AnyPhone")
        }
        try await save("a-dark-panel", PanelView(), 344, 680)
        NSApp.appearance = nil
        try await save("4-side-by-side", BesideView(), 400, 540)
        try await save("4-settings", SettingsView(), 440, 520)
        try await keyboard(main, seen)
        await measureTargets()
        try await tooMuch(phone, main)
    }

    /// Connected, and nothing has arrived yet: every page says so.
    private static func nothingThere() async throws {
        let model = Model.shared
        for p in Page.allCases {
            Windows.show(p)
            try await Task.sleep(for: .milliseconds(250))
            try await saveWindow("b-none-\(p.rawValue)", "AnyPhone")
        }
        await check("a phone that has not told how it is counts as connected", seconds: 0) { model.isConnected && model.phone?.status == nil }
        try await save("b-none-panel", PanelView(), 344, 400)
    }

    /// Names that are too long, several scripts, many of everything: what real phones hold.
    private static func tooMuch(_ phone: Engine, _ main: NSWindow) async throws {
        let model = Model.shared, now = UInt64(Date.now.timeIntervalSince1970 * 1000)
        let long = "Dr. Venkatasubramanian Ramanathan Iyer, Shared Inbox of the Western Region"
        let words = "The meeting has been moved to the large room on the fourth floor because the projector in the small one is being repaired. Please bring the printed copies, the signed agreement and a charger, and tell everyone who does not read this in time. https://example.com/a/very/long/address/that/does/not/break/anywhere/because/it/has/no/spaces/at/all"
        phone.send(WireNotification(key: "x1", app: "chat", appName: "Business Messenger for Work and Home", title: long, text: words, whenMs: now, actions: [WireAction(title: "Reply to everyone", reply: true), WireAction(title: "Mark as read and archive"), WireAction(title: "Mute for eight hours")]))
        phone.send(WireNotification(key: "x2", app: "bank", appName: "Messages", title: "Verification", text: "G-48291377 is your code", whenMs: now, code: "G-48291377"))
        phone.send(WireNotification(key: "x3", app: "ride", appName: "Rides", title: "Boarding has started", text: "Gate has changed", whenMs: now, ongoing: true, progress: 100, brief: "Gate 42B, now"))
        phone.send(WireNotification(key: "x4", app: "chat", appName: "Chat", title: "سارة", text: "هل نلتقي غدًا في الساعة الثامنة مساءً؟", whenMs: now))
        phone.send(WireNotification(key: "x5", app: "chat", appName: "Chat", title: "", text: "", whenMs: now))
        for i in 0..<12 { phone.send(WireNotification(key: "y\(i)", app: "chat", appName: "Chat", title: "Group \(i)", text: "Message \(i)", whenMs: now - UInt64(i) * 90_000_000)) }
        phone.send(WireSms(id: 70, thread: 7, with: ["+447700900331", "+447700900332", "+447700900333"], body: words, whenMs: now, outgoing: false, state: .received))
        phone.send(WireSms(id: 71, thread: 7, with: ["+447700900331", "+447700900332", "+447700900333"], body: "هل نلتقي غدًا؟ 👍🏽 " + words, whenMs: now, outgoing: true, state: .failed))
        for i in 0..<30 {
            let id = UInt64(100 + i), at: UInt64 = now - 86_400_000 * UInt64(i + 1)
            phone.send(WireSms(id: id, thread: id, with: ["+447700900\(100 + i)"], body: "Hello \(i)", whenMs: at, outgoing: false, state: .received))
        }
        phone.send(WireContacts(all: [WireContact(id: 1, name: long, numbers: ["7700900111"]), WireContact(id: 2, name: "Ravi Shah", numbers: ["+447700900222"])]))
        var calls: [WireCallLogEntry] = []
        for i in 0..<40 {
            let at: UInt64 = now - UInt64(i) * 40_000_000
            calls.append(WireCallLogEntry(name: i == 0 ? long : "", number: "7700900\(111 + i)", whenMs: at, seconds: UInt32(i) * 400, missed: i % 3 == 0))
        }
        phone.send(WireCallLog(entries: calls))
        phone.send(WireNowPlaying(appName: "Music", title: "Symphony No. 9 in D minor, Op. 125, fourth movement", artist: "Philharmonic Orchestra and Choir of the City", playing: false, positionMs: 0, lengthMs: 1, volume: 100))
        phone.send(WirePage(url: "https://en.wikipedia.org/wiki/" + String(repeating: "long", count: 20), title: "A page whose title goes on and on and does not come to an end soon"))
        model.take(0, WireFileProgress(id: 9001, name: "Family reunion, the whole evening in one very long recording.mp4", done: 1_234_567_890, size: 4_294_967_296, incoming: true))
        let clips: [String] = [words, "https://example.com/" + String(repeating: "x", count: 120), "a", "one\ntwo\nthree\nfour\nfive\nsix"]
        for (i, t) in clips.enumerated() {
            phone.send(WireClipChanged(format: 0, data: Data(t.utf8)), to: 0)
            await check("clip \(i) of all sizes arrives", seconds: 3) { model.clips.contains { $0.text == t } }
        }
        await check("much arrives", seconds: 5) { model.notifications.count >= 17 && model.conversations.count >= 34 && model.calls.count == 40 }
        phone.send(WireCall(id: "phone", appName: "Phone", number: "7700900111", state: .ringing, can: [.answer, .decline, .silence]))
        await check("a call from someone with a long name", seconds: 3) { model.call != nil }
        try await saveWindow("c-call", "Call")
        model.command(.answer)
        phone.send(WireCall(id: "phone", appName: "Phone", number: "7700900111", state: .active, sinceMs: now - 12_345_000, can: [.hangUp, .mute, .speakOnMac]))
        await check("and it goes on for hours", seconds: 3) { model.call?.state == .active }
        try await saveWindow("c-call-hours", "Call")
        phone.send(WireCall(id: "phone", appName: "Phone", number: "7700900111", state: .ended))
        Windows.place.conversation = 7
        model.drafts[100] = Draft(text: "Not finished yet")
        for (name, width) in [("narrow", 544.0), ("usual", 1080.0)] {
            main.setContentSize(NSSize(width: width, height: 640))
            for p in [Page.phone, .messages, .calls, .notifications, .clipboard] {
                Windows.show(p)
                try await Task.sleep(for: .milliseconds(400))
                try await saveWindow("c-\(p.rawValue)-\(name)", "AnyPhone")
            }
        }
        try await save("c-panel", PanelView(), 344, 720)
        model.take(0, WireFileDone(name: "Family reunion, the whole evening in one very long recording.mp4", path: "", size: 0, incoming: true, error: nil))
        for k in ["x1", "x2", "x3", "x4", "x5"] { phone.send(WireRemoved(key: k)) }
        for i in 0..<12 { phone.send(WireRemoved(key: "y\(i)")) }
        phone.send(WirePage(url: "", title: ""))
        await check("and goes again", seconds: 5) { model.notifications.count == 3 && model.pages.onPhone == nil }
        try sample(phone)
        Windows.place.conversation = 1
    }

    // MARK: - The grid

    /// No plan has a hole, the arrow keys reach every tile, every name fits the smallest tile there can be.
    private static func plans() async {
        let all = [PanelView.plan, Plan(["abcd"]), Plan(["123", "456", "789", "*0#"])] + (1...12).map { Plan.rows($0, columns: 4, wide: 1) }
        await check("no plan has a hole or an overlap", seconds: 0) { all.allSatisfy(\.isFull) }
        await check("the arrow keys reach every tile", seconds: 0) {
            all.allSatisfy { p in
                var seen = Set<Character>(), left = [p.next(from: " ", .down)!]
                while let c = left.popLast() { if seen.insert(c).inserted { left += [.left, .right, .up, .down].compactMap { p.next(from: c, $0) } } }
                return seen.count == p.places.count
            }
        }
        await check("groups of four, and nothing in two of them", seconds: 0) {
            let names = PhonePage.groups.flatMap(\.names)
            return PhonePage.groups.allSatisfy { $0.names.count == 4 } && Set(names).count == names.count && Set(names + ["Screen", "Find"]) == Set(PhoneActions.all().keys)
        }
        let room = Space.cell - ActionModule.edge * 2
        for n in PhoneActions.all().values.map(\.title) + ["Stop"] {
            var lines = 1, at: CGFloat = 0
            for w in n.split(separator: " ") {
                let width = ActionModule.width(String(w))
                if width > room { lines = 9 }
                if at > 0 && at + 3 + width > room { (lines, at) = (lines + 1, 0) }
                at += (at > 0 ? 3 : 0) + width
            }
            await check("the name \(n) fits", seconds: 0) { lines <= 2 }
        }
    }

    /// The page as it was really laid out, in every size: columns, gaps, edges that meet, contents in
    /// the middle of their tiles, and what is left empty below.
    private static func grid(_ main: NSWindow) async throws {
        Windows.show(.phone)
        for height in [560.0, 640, 900] {
            for width in stride(from: 544.0, through: 1744, by: height == 640 ? 60 : 240) {
                main.setContentSize(NSSize(width: width, height: height))
                Measured.frames = [:]
                main.contentView?.needsLayout = true
                try await Task.sleep(for: .milliseconds(200))
                // Only what moved reports itself, so ask for one more move.
                main.setContentSize(NSSize(width: width + 1, height: height + 1))
                try await Task.sleep(for: .milliseconds(100))
                main.setContentSize(NSSize(width: width, height: height))
                try await Task.sleep(for: .milliseconds(150))
                // As large as the screen allowed.
                let view = main.contentView!.bounds.size, (width, height) = (Double(view.width), Double(view.height))
                let f = Measured.frames, tiles = f.filter { $0.key.hasPrefix("tile ") }.map(\.value).sorted { ($0.minY, $0.minX) < ($1.minY, $1.minX) }
                guard let phone = f["phone"], let feed = f["feed"], tiles.count == 12 else {
                    await check("grid at \(Int(width))x\(Int(height)): found \(f.count) parts", seconds: 0) { false }
                    continue
                }
                var wrong: [String] = []
                func same(_ a: CGFloat, _ b: CGFloat, _ what: String, by: CGFloat = 0.6) { if abs(a - b) > by { wrong.append("\(what) \(a) and \(b)") } }
                for row in 0..<3 {
                    let r = Array(tiles[(row * 4)..<(row * 4 + 4)])
                    for i in 0..<4 {
                        same(r[i].minX, tiles[i].minX, "column")
                        same(r[i].width, tiles[0].width, "tile width")
                        same(r[i].height, tiles[0].height, "tile height")
                        same(r[i].minY, r[0].minY, "row")
                        if i > 0 { same(r[i].minX - r[i - 1].maxX, 8, "gap") }
                    }
                    same(r[0].minY - (row == 0 ? phone : tiles[row * 4 - 1]).maxY, PhonePage.heading, "space above a group")
                }
                same(phone.minX, tiles[0].minX, "left edges")
                same(phone.maxX, tiles[3].maxX, "right edges")
                let isBeside = feed.minX > phone.maxX, edge = width < 720 ? 16.0 : 24.0
                if isBeside {
                    same(feed.minY, phone.minY, "tops")
                    same(feed.maxY, tiles[11].maxY, "bottoms")
                    same(feed.width, phone.width, "halves")
                    same(feed.minX - phone.maxX, 24, "space between halves")
                } else {
                    same(feed.minX, phone.minX, "left edges")
                    same(feed.maxX, phone.maxX, "right edges")
                }
                // The page lies in the middle of its pane. A scroll bar may take a little on the right.
                let left = phone.minX - 185, right = width - (isBeside ? feed : phone).maxX
                same(left, right, "margins", by: 17)
                if left < edge - 1 { wrong.append("margin \(left)") }
                for (name, inside) in f where name.hasPrefix("inside ") {
                    guard let t = f["tile " + name.dropFirst(7)] else { continue }
                    same(inside.midX, t.midX, "middle of \(name)")
                    same(inside.midY, t.midY, "middle of \(name)")
                }
                let below = height - max(feed.maxY, tiles[11].maxY)
                if isBeside && below > 60 { wrong.append("\(Int(below)) empty below") }
                if tiles[0].width < 71.5 { wrong.append("tile only \(tiles[0].width) wide") }
                await check("grid at \(Int(width))x\(Int(height)): \(isBeside ? "two halves" : "one column"), tiles \(Int(tiles[0].width))x\(Int(tiles[0].height)), \(Int(below)) to the edge\(wrong.isEmpty ? "" : "; " + wrong.joined(separator: ", "))", seconds: 0) { wrong.isEmpty }
            }
        }
    }

    private static func press(_ code: UInt16, _ characters: String, _ w: NSWindow) {
        for t in [NSEvent.EventType.keyDown, .keyUp] {
            if let e = NSEvent.keyEvent(with: t, location: .zero, modifierFlags: (123...126).contains(code) ? [.numericPad, .function] : [], timestamp: ProcessInfo.processInfo.systemUptime, windowNumber: w.windowNumber, context: nil, characters: characters, charactersIgnoringModifiers: characters, isARepeat: false, keyCode: code) { NSApp.postEvent(e, atStart: false) }
        }
    }

    /// Tab to the first group, the arrow keys to Mic, Return.
    private static func keyboard(_ main: NSWindow, _ seen: Seen) async throws {
        let model = Model.shared, right = String(UnicodeScalar(NSRightArrowFunctionKey)!)
        main.setContentSize(NSSize(width: 1080, height: 680))
        Windows.show(.phone)
        await check("and is not marked before it is used", seconds: 0) { !KeyUse.shared.isOn }
        main.makeFirstResponder(nil)
        try await Task.sleep(for: .milliseconds(300))
        var tabs = 0
        while !model.listening && tabs < 4 {
            press(48, "\t", main)
            try await Task.sleep(for: .milliseconds(150))
            for _ in 0..<2 { press(124, right, main); try await Task.sleep(for: .milliseconds(60)) }
            if tabs == 1 { try await saveWindow("9-keyboard", "AnyPhone") }
            press(36, "\r", main)
            try await Task.sleep(for: .milliseconds(200))
            tabs += 1
        }
        await check("where the keyboard is can be seen", seconds: 0) { KeyUse.shared.isOn }
        await check("the keyboard alone starts the microphone", seconds: 1) { model.listening && seen.take(WireMicStart.self) != nil }
        if model.listening { model.toggleMicrophone() }
        await check("and it stops again", seconds: 3) { seen.take(WireStreamStop.self)?.stream == 4 }
        Windows.show(.phone)
    }

    /// Everything that can be clicked, measured the way VoiceOver finds it.
    private static func measureTargets() async {
        var all: [(String, CGSize)] = []
        for p in Page.allCases {
            Windows.show(p)
            try? await Task.sleep(for: .milliseconds(500))
            let pid = getpid()
            // On the main thread: for its own windows macOS calls straight into SwiftUI.
            all += { () -> [(String, CGSize)] in
                var found: [(String, CGSize)] = [], left = 4000
                func value(_ e: AXUIElement, _ name: String) -> CFTypeRef? {
                    var v: CFTypeRef?
                    return AXUIElementCopyAttributeValue(e, name as CFString, &v) == .success ? v : nil
                }
                func walk(_ e: AXUIElement) {
                    left -= 1
                    guard left > 0 else { return }
                    let role = value(e, kAXRoleAttribute) as? String ?? "", sub = value(e, kAXSubroleAttribute) as? String ?? ""
                    if role == kAXButtonRole as String || role == kAXMenuButtonRole as String, !["AXCloseButton", "AXMinimizeButton", "AXZoomButton", "AXFullScreenButton"].contains(sub), let s = value(e, kAXSizeAttribute) {
                        var size = CGSize.zero
                        AXValueGetValue(s as! AXValue, .cgSize, &size)
                        let name = [kAXDescriptionAttribute, kAXTitleAttribute, kAXHelpAttribute].lazy.compactMap { value(e, $0 as String) as? String }.first { !$0.isEmpty } ?? "no name"
                        found.append((name, size))
                    }
                    // The ends of a slider and the parts of a scroll bar are not buttons to anyone.
                    if role == kAXSliderRole as String || role == kAXScrollBarRole as String { return }
                    for c in value(e, kAXChildrenAttribute) as? [AXUIElement] ?? [] { walk(c) }
                }
                let app = AXUIElementCreateApplication(pid)
                AXUIElementSetMessagingTimeout(app, 5)
                for w in value(app, kAXWindowsAttribute) as? [AXUIElement] ?? [] { walk(w) }
                return found
            }()
        }
        var smallest: [String: CGSize] = [:]
        for (n, s) in all where s.height > 0 { if let o = smallest[n], o.width * o.height <= s.width * s.height { continue }; smallest[n] = s }
        let under28 = smallest.filter { min($0.value.width, $0.value.height) < 27.5 }.sorted { $0.value.height < $1.value.height }
        print("  \(smallest.count) different buttons, \(smallest.count - under28.count) of at least 28 points; smaller: \(under28.map { "\($0.key) \(Int($0.value.width))x\(Int($0.value.height))" }.joined(separator: ", "))")
        await check("every button is at least 24 points and has a name", seconds: 0) { smallest.count > 30 && smallest["no name"] == nil && smallest.values.allSatisfy { min($0.width, $0.height) >= 24 } }
    }

    private static func gone(_ phone: Engine) async throws {
        let model = Model.shared
        phone.stop()
        await check("a phone that leaves is told apart", seconds: 40) { !model.isConnected && model.phones.count == 1 }
        Windows.show(.phone)
        try await saveWindow("8-away", "AnyPhone")
        try await save("8-away-panel", PanelView(), 344, 480)
    }

    // MARK: - New in 0.4

    private static func newer(_ phone: Engine, _ seen: Seen) async throws {
        let model = Model.shared, now = UInt64(Date.now.timeIntervalSince1970 * 1000)
        phone.send(WireNotification(key: "c", app: "ride", appName: "Rides", title: "Your driver is 4 minutes away", text: "White hatchback, GJ 16", whenMs: now, ongoing: true, progress: 60, brief: "4 min"))
        await check("live progress is short enough for the menu bar") { model.liveNote == "4 min" }

        phone.send(WirePage(url: "https://en.wikipedia.org/wiki/Raga", title: "Raga"))
        await check("the phone's web page is offered") { model.pages.onPhone?.title == "Raga" }
        try await save("4-panel-page", PanelView(), 344, 680)
        phone.send(WirePage(url: "", title: ""))
        await check("and withdrawn") { model.pages.onPhone == nil }

        NSPasteboard.general.clearContents()
        Capture.shared.toClipboard(.photo)
        var asked: WireCaptureWanted?
        await check("a photo is asked for") { asked = seen.take(WireCaptureWanted.self); return asked?.kind == .photo }
        phone.send(WireCaptured(request: asked?.request ?? 0, picture: tile(3, .jpeg)))
        await check("and is ready to be pasted") { NSImage(pasteboard: .general) != nil }
        await service(phone, seen)

        model.sendText("Look at this", to: ["+447700900111"], sim: nil, picture: Composer.jpeg(tile(5, .png)))
        await check("a picture goes out with a message") { seen.take(WireSmsSend.self).map { $0.picture?.starts(with: [0xFF, 0xD8]) == true && $0.body == "Look at this" } == true }

        phone.send(WireRing(on: true))
        await check("this Mac can be found") { Alarm.shared.isOn }
        phone.send(WireRing(on: false))
        await check("and falls silent again") { !Alarm.shared.isOn }

        phone.send(WireWidgets(all: [WireWidget(id: "w1", app: "app.clock", name: "Clock", width: 180, height: 110), WireWidget(id: "w2", app: "app.calendar", name: "Calendar, next event", width: 320, height: 160)]))
        await check("the phone's widgets are listed") { model.widgets.available.count == 2 }
        model.widgets.add(model.widgets.available[1])
        var wanted: WireWidgetShow?
        await check("one goes on the desktop") { wanted = seen.take(WireWidgetShow.self); return wanted != nil }
        phone.send(WireWidgetPicture(slot: wanted?.slot ?? 0, png: tile(7, .png)))
        await check("its picture arrives") { model.widgets.pictures[wanted?.slot ?? 0] != nil }
        try await saveWindow("4-widget", model.widgets.placed[0].name)
        Windows.show(.widgets)
        try await Task.sleep(for: .milliseconds(400))
        try await saveWindow("5-widgets", "AnyPhone")
        model.widgets.remove(wanted?.slot ?? 0)
        await check("and it can be taken off again") { seen.take(WireWidgetHide.self) != nil && model.widgets.placed.isEmpty }
    }

    /// The way another app asks: it waits in a call until the picture is there.
    private static func service(_ phone: Engine, _ seen: Seen) async {
        let p = NSPasteboard(name: .init("selftest"))
        var isDone = false
        // From the run loop, as macOS does it; inside a task the main queue would stand still.
        RunLoop.main.perform(inModes: [.common]) {
            MainActor.assumeIsolated {
                var e: NSString = ""
                Capture.shared.scanPage(p, userData: "", error: &e)
                isDone = true
            }
        }
        DispatchQueue.global().async {
            for _ in 0..<500 {
                if let a = seen.take(WireCaptureWanted.self) { phone.send(WireCaptured(request: a.request, picture: tile(9, .jpeg))); return }
                usleep(20_000)
            }
        }
        await check("another app gets its scan through the Services menu", seconds: 20) { isDone && NSImage(pasteboard: p) != nil }
        p.releaseGlobally()
    }

    private static func post(_ type: CGEventType, _ at: CGPoint, dx: Int = 0, dy: Int = 0) {
        let e = CGEvent(mouseEventSource: nil, mouseType: type, mouseCursorPosition: at, mouseButton: .left)
        e?.setIntegerValueField(.mouseEventDeltaX, value: Int64(dx))
        e?.setIntegerValueField(.mouseEventDeltaY, value: Int64(dy))
        e?.post(tap: .cghidEventTap)
    }

    private static func pointer(_ seen: Seen, _ ok: (WirePointer) -> Bool) -> Bool {
        while let p = seen.take(WirePointer.self) { if ok(p) { return true } }
        return false
    }

    /// Only told, not demanded: macOS asks a person before one app may question another.
    private static func browser(_ seen: Seen) async {
        let pages = Model.shared.pages
        _ = try? await NSWorkspace.shared.open([URL(string: "https://example.com/")!], withApplicationAt: URL(filePath: "/Applications/Safari.app"), configuration: .init())
        try? await Task.sleep(for: .seconds(6))
        pages.set(true)
        var page: WirePage?
        for _ in 0..<60 where page == nil {
            page = seen.take(WirePage.self)
            try? await Task.sleep(for: .milliseconds(200))
        }
        print("NOTE the page in the Mac's browser: \(page.map { "\($0.url), \($0.title)" } ?? "not answered; in front is \(NSWorkspace.shared.frontmostApplication?.localizedName ?? "nothing")")")
        pages.set(false)
        NSRunningApplication.runningApplications(withBundleIdentifier: "com.apple.Safari").forEach { $0.terminate() }
    }

    /// Real mouse events against the edge of the real screen.
    private static func besideThePhone(_ phone: Engine, _ seen: Seen) async throws {
        let model = Model.shared, beside = model.beside
        print("  accessibility allowed: \(AXIsProcessTrusted())")
        phone.send(WireScreen(width: 1080, height: 2340, dpi: 420, usable: true))
        await check("the phone's screen is known") { beside.screen?.width == 1080 }
        beside.side = .right
        beside.set(true)
        let b = CGDisplayBounds(CGMainDisplayID()), edge = CGPoint(x: b.maxX - 1, y: b.midY)
        post(.mouseMoved, CGPoint(x: b.midX, y: b.midY))
        for _ in 0..<4 { post(.mouseMoved, edge, dx: 8); try await Task.sleep(for: .milliseconds(15)) }
        await check("touching the edge is not enough", seconds: 0.2) { !beside.isThere }
        for _ in 0..<8 { post(.mouseMoved, edge, dx: 12); try await Task.sleep(for: .milliseconds(15)) }
        await check("pushing on reaches the phone", seconds: 3) { beside.isThere }
        await check("its pointer comes in at the left, half way down", seconds: 3) { pointer(seen) { $0.stream == 8 && $0.phase == .hover && $0.x < 6000 && abs(Int($0.y) - 32767) < 1500 } }
        for _ in 0..<10 { post(.mouseMoved, edge, dx: 15, dy: -10); try await Task.sleep(for: .milliseconds(12)) }
        post(.leftMouseDown, edge)
        post(.leftMouseUp, edge)
        await check("a click lands on the phone", seconds: 3) { pointer(seen) { $0.phase == .down && $0.x > 20000 && $0.y < 32000 } }
        for down in [true, false] { CGEvent(keyboardEventSource: nil, virtualKey: 0, keyDown: down)?.post(tap: .cghidEventTap) }
        await check("so do keys", seconds: 3) { seen.take(WireTyped.self).map { $0.stream == 8 && $0.text == "a" } == true }
        for _ in 0..<40 where beside.isThere { post(.mouseMoved, edge, dx: -30); try await Task.sleep(for: .milliseconds(12)) }
        await check("moving back returns the mouse", seconds: 3) { !beside.isThere && pointer(seen) { $0.phase == .cancel } }
        beside.set(false)
    }

    /// What two fingers on the phone become, read back the way an app gets it.
    private static func twoFingers() async {
        let hand = RemoteHand(), at = CGEvent(source: nil)?.location ?? .zero
        var under: CGDirectDisplayID = CGMainDisplayID(), n: UInt32 = 0
        CGGetDisplaysWithPoint(at, 1, &under, &n)
        hand.display = under
        var got: [NSEvent] = []
        hand.caught = { e in NSEvent(cgEvent: e).map { got.append($0) } }
        func send(_ stage: WireTouchStage, dy: Int32 = 0, speed: Int32? = nil, zoom: Int32? = nil) {
            hand.scroll(WireScroll(stream: SecondDisplay.stream, dy: dy, stage: stage, speedX: speed == nil ? nil : 0, speedY: speed, zoom: zoom))
        }
        send(.begin, dy: 21)
        for _ in 0..<9 { send(.move, dy: 21) }
        await check("two fingers scroll as on a trackpad, to the pixel", seconds: 0) {
            got.first?.phase == .began && got.dropFirst().allSatisfy { $0.phase == .changed } && got.reduce(0) { $0 + $1.scrollingDeltaY } == 105
        }
        got = []
        let start = ContinuousClock.now
        send(.lift, speed: 3000)
        await check("the page glides on and comes to rest", seconds: 5) { got.last?.momentumPhase == .ended }
        let glide = got.filter { $0.type == .scrollWheel && $0.momentumPhase != [] }, way = glide.reduce(0) { $0 + $1.scrollingDeltaY }
        print("  \(Int(way)) points in \(ContinuousClock.now - start), \(glide.count) steps")
        await check("as far as its speed says, in ever smaller steps", seconds: 0) {
            abs(way - 600) < 30 && glide.first?.momentumPhase == .began && got.first?.phase == .ended
                && glide.prefix(10).reduce(0) { $0 + $1.scrollingDeltaY } > glide.suffix(11).reduce(0) { $0 + $1.scrollingDeltaY }
        }
        got = []
        send(.begin, dy: 20)
        send(.lift, speed: -4000)
        try? await Task.sleep(for: .milliseconds(100))
        for p in [WirePointerPhase.hover, .down, .up] { hand.pointer(WirePointer(stream: SecondDisplay.stream, phase: p, x: 30000, y: 30000, buttons: p == .down ? 1 : 0)) }
        let after = got.count
        try? await Task.sleep(for: .milliseconds(100))
        await check("a touch stops it, and is no click", seconds: 0) { got.count == after && !got.contains { $0.type == .leftMouseDown } && got.contains { $0.momentumPhase == .ended } }
        hand.pointer(WirePointer(stream: SecondDisplay.stream, phase: .hover, x: 30000, y: 30000))
        hand.pointer(WirePointer(stream: SecondDisplay.stream, phase: .down, x: 30000, y: 30000, buttons: 1))
        await check("the next touch clicks again", seconds: 0) { got.last?.type == .leftMouseDown }
        got = []
        send(.begin, zoom: 300)
        send(.move, zoom: 500)
        send(.lift, zoom: 0)
        await check("a pinch arrives as a pinch", seconds: 0) {
            got.count == 4 && got.allSatisfy { $0.type == .magnify } && got.first?.phase == .began && got.last?.phase == .ended && abs(got.reduce(0) { $0 + $1.magnification } - 0.08) < 0.001
        }
        hand.caught = nil
        hand.display = 0
    }

    /// The Mac's new display, filmed, encoded, sent and decoded again as the phone would.
    private static func secondDisplay(_ phone: Engine, _ seen: Seen) async throws {
        let model = Model.shared, second = model.second
        display.setCodec(.h264)
        display.keyWanted = { phone.send(WireKeyframeWanted(stream: SecondDisplay.stream)) }
        second.toggle()
        await check("the phone is asked to be a display") { seen.take(WireDisplayWanted.self)?.on == true }
        phone.send(WireDisplayReady(width: 2340, height: 1080, dpi: 420, fps: 60))
        await check("macOS has another display", seconds: 20) { second.state == .on }
        guard let b = second.bounds, let id = NSScreen.screens.first(where: { ($0.deviceDescription[.init("NSScreenNumber")] as? NSNumber)?.uint32Value == second.id }) else {
            await check("and apps can use it", seconds: 0) { false }
            print("  offered: \(second.modes)")
            return
        }
        print("  \(Int(b.width)) x \(Int(b.height)) points, \(id.backingScaleFactor) pixels each; offered: \(second.modes)")
        let w = NSWindow(contentRect: id.frame, styleMask: [.borderless], backing: .buffered, defer: false)
        w.isReleasedWhenClosed = false
        w.level = .screenSaver
        w.backgroundColor = .init(srgbRed: 0.9, green: 0.1, blue: 0.1, alpha: 1)
        w.setFrame(id.frame, display: true)
        w.orderFrontRegardless()
        await check("a window on it is seen on the phone", seconds: 15) { middle().map { $0.0 > 180 && $0.1 < 90 } == true }
        if let c = display.current { print("  picture \(CVPixelBufferGetWidth(c)) x \(CVPixelBufferGetHeight(c))") }
        var took: [Double] = []
        for i in 0..<20 {
            try await Task.sleep(for: .milliseconds(120))
            let isGreen = i % 2 == 0, start = ContinuousClock.now
            w.backgroundColor = isGreen ? .init(srgbRed: 0.1, green: 0.8, blue: 0.1, alpha: 1) : .init(srgbRed: 0.9, green: 0.1, blue: 0.1, alpha: 1)
            w.displayIfNeeded()
            while ContinuousClock.now - start < .seconds(2) {
                if let m = middle(), (m.1 > m.0) == isGreen { break }
                try await Task.sleep(for: .milliseconds(1))
            }
            took.append(Double((ContinuousClock.now - start).components.attoseconds) / 1e15 + Double((ContinuousClock.now - start).components.seconds) * 1000)
        }
        took.sort()
        print("  from a change on the display to the decoded picture: median \(Int(took[10])) ms, slowest \(Int(took[19])) ms")
        await check("changes arrive at once", seconds: 0) { took[10] < 150 }
        phone.send(WirePointer(stream: SecondDisplay.stream, phase: .hover, x: 32767, y: 32767))
        await check("touching the phone moves the mouse there", seconds: 3) { CGEvent(source: nil).map { hypot($0.location.x - b.midX, $0.location.y - b.midY) < 3 } == true }
        w.close()
        phone.send(WireStreamStop(stream: SecondDisplay.stream))
        // Asked of macOS itself: a display kept by mistake would hold on to windows, and to its place.
        func isListed(_ id: CGDirectDisplayID?) -> Bool {
            var all = [CGDirectDisplayID](repeating: 0, count: 16), n: UInt32 = 0
            CGGetOnlineDisplayList(16, &all, &n)
            return id.map(all.prefix(Int(n)).contains) ?? false
        }
        let was = id.deviceDescription[.init("NSScreenNumber")] as? UInt32
        await check("the display goes with the phone") { second.state == .off && second.bounds == nil && !isListed(was) }
        second.toggle()
        phone.send(WireDisplayReady(width: 2340, height: 1080, dpi: 420, fps: 60))
        await check("and comes back the next time", seconds: 20) { second.state == .on && isListed(second.id) }
        phone.send(WireDisplayReady(width: 2400, height: 1080, dpi: 420, fps: 60))
        await check("also when the phone's screen changes its size", seconds: 20) { second.state == .on && second.bounds?.width == 1200 && isListed(second.id) }
        phone.send(WireStreamStop(stream: SecondDisplay.stream))
        await check("then it is gone again") { second.state == .off && !isListed(second.id) }
    }

    /// Red, green and blue in the middle of what the phone shows.
    private static func middle() -> (Int, Int, Int)? {
        guard let p = display.current else { return nil }
        CVPixelBufferLockBaseAddress(p, .readOnly)
        defer { CVPixelBufferUnlockBaseAddress(p, .readOnly) }
        guard let base = CVPixelBufferGetBaseAddress(p) else { return nil }
        let at = CVPixelBufferGetHeight(p) / 2 * CVPixelBufferGetBytesPerRow(p) + CVPixelBufferGetWidth(p) / 2 * 4
        let b = base.advanced(by: at).assumingMemoryBound(to: UInt8.self)
        return (Int(b[2]), Int(b[1]), Int(b[0]))
    }

    private static func sample(_ phone: Engine) throws {
        let now = UInt64(Date.now.timeIntervalSince1970 * 1000)
        phone.send(WireStatus(battery: 82, signal: 3, network: .wifi))
        phone.send(WireContacts(all: [
            WireContact(id: 1, name: "Asha Patel", numbers: ["7700900111"]),
            WireContact(id: 2, name: "Ravi Shah", numbers: ["+447700900222"]),
            WireContact(id: 3, name: "Home", numbers: ["02646 233333"]),
        ]))
        phone.send(WireNotification(key: "a", app: "chat", appName: "Chat", title: "Asha Patel", text: "Are we still on for dinner at eight?", whenMs: now, actions: [WireAction(title: "Reply", reply: true), WireAction(title: "Mark as read")]))
        phone.send(WireNotification(key: "b", app: "bank", appName: "Messages", title: "Bank", text: "482913 is your one-time code. Do not share it.", whenMs: now - 60_000, code: "482913"))
        phone.send(WireNotification(key: "c", app: "ride", appName: "Rides", title: "Your driver is 4 minutes away", text: "White hatchback, GJ 16", whenMs: now - 120_000, ongoing: true, progress: 60))
        let texts: [(UInt64, UInt64, String, String, Bool)] = [
            (1, 1, "+447700900111", "The documents are ready to sign.", false), (2, 1, "+447700900111", "Great, I'll come by after lunch.", true),
            (3, 1, "+447700900111", "Perfect. Bring the originals too.", false), (4, 2, "+447700900222", "કાલે મળીએ?", false), (5, 3, "BANKALERT", "482913 is your one-time code.", false),
        ]
        for (id, thread, from, body, out) in texts {
            phone.send(WireSms(id: id, thread: thread, with: [from], body: body, whenMs: now - (6 - id) * 600_000, outgoing: out, state: out ? .sent : .received))
        }
        phone.send(WireSms(id: 1 << 40 + 1, thread: 1, with: ["+447700900111"], body: "The signed page", whenMs: now - 60_000, outgoing: false, state: .received, pictures: [tile(4, .jpeg)]))
        phone.send(WireCallLog(entries: [
            WireCallLogEntry(name: "", number: "7700900222", whenMs: now - 3_600_000, seconds: 0, missed: true),
            WireCallLogEntry(name: "Asha Patel", number: "7700900111", whenMs: now - 7_200_000, seconds: 184, outgoing: true),
            WireCallLogEntry(name: "Home", number: "02646233333", whenMs: now - 9_000_000, seconds: 62),
            WireCallLogEntry(name: "", number: "+441632960123", whenMs: now - 90_000_000, seconds: 0, missed: true),
            WireCallLogEntry(name: "Ravi Shah", number: "7700900222", whenMs: now - 95_000_000, seconds: 731, outgoing: true),
        ]))
        phone.send(WireNowPlaying(appName: "Music", title: "Morning Raga", artist: "Sitar Ensemble", playing: true, positionMs: 60_000, lengthMs: 240_000, volume: 60))
    }

    private static func answerListing(_ phone: Engine, _ seen: Seen) async throws {
        var asked: WireListWanted?
        await check("a folder is asked for") { asked = seen.take(WireListWanted.self); return asked != nil }
        guard let asked else { return }
        let now = UInt64(Date.now.timeIntervalSince1970 * 1000), photos = asked.path == "photos:"
        let names = photos ? (1...12).map { "DCIM/Camera/\($0).\($0 % 5 == 0 ? "mp4" : "jpg")" } : ["DCIM", "Documents", "Download", "Music", "notes.txt", "invoice.pdf"]
        phone.send(WireListing(request: asked.request, entries: names.map { WireEntry(name: $0, size: 2_400_000, modifiedMs: now, folder: !$0.contains(".")) }))
        guard photos else { return }
        try await Task.sleep(for: .milliseconds(600))
        while let t = seen.take(WireThumbnailWanted.self) {
            phone.send(WireThumbnail(request: t.request, jpeg: tile(Int(t.request), .jpeg)))
        }
    }

    /// What stands in for pictures: an app's icon with a symbol, or a landscape at some hour of the day.
    private static func tile(_ n: Int, _ type: NSBitmapImageRep.FileType, symbol: String? = nil) -> Data {
        let image = NSImage(size: NSSize(width: 240, height: 240), flipped: false) { r in
            let hue = CGFloat(n * 5 % 12) / 12
            func color(_ h: CGFloat, _ s: CGFloat, _ b: CGFloat) -> NSColor { NSColor(hue: h.truncatingRemainder(dividingBy: 1), saturation: s, brightness: b, alpha: 1) }
            if type == .png {
                NSGradient(starting: color(hue, 0.5, 0.78), ending: color(hue, 0.62, 0.6))!.draw(in: NSBezierPath(roundedRect: r, xRadius: 54, yRadius: 54), angle: -90)
                let config = NSImage.SymbolConfiguration(pointSize: 104, weight: .medium).applying(.init(paletteColors: [.white]))
                if let i = NSImage(systemSymbolName: symbol ?? "square.fill", accessibilityDescription: nil)?.withSymbolConfiguration(config) {
                    i.draw(in: NSRect(x: 120 - i.size.width / 2, y: 120 - i.size.height / 2, width: i.size.width, height: i.size.height))
                }
                return true
            }
            NSGradient(starting: color(hue, 0.18, 0.97), ending: color(hue + 0.08, 0.5, 0.78))!.draw(in: r, angle: 90)
            NSColor(white: 1, alpha: 0.85).setFill()
            NSBezierPath(ovalIn: NSRect(x: 40 + CGFloat(n * 37 % 120), y: 140, width: 40, height: 40)).fill()
            for (i, base) in [100.0, 68, 34].enumerated() {
                let hill = NSBezierPath()
                hill.move(to: .zero)
                for x in stride(from: 0.0, through: 240, by: 4) { hill.line(to: NSPoint(x: x, y: base + 22 * sin(x / (34 + Double(i) * 12) + Double(n * (i + 2))))) }
                hill.line(to: NSPoint(x: 240, y: 0))
                hill.close()
                color(hue + 0.12, 0.35 + 0.1 * CGFloat(i), 0.62 - 0.16 * CGFloat(i)).setFill()
                hill.fill()
            }
            return true
        }
        return NSBitmapImageRep(data: image.tiffRepresentation!)!.representation(using: type, properties: [:])!
    }

    /// A sheet lying at an angle, with a dark mark near its top left corner.
    private static func checkScan() {
        let c = CGContext(data: nil, width: 1200, height: 900, bitsPerComponent: 8, bytesPerRow: 0, space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)!
        c.setFillColor(CGColor(red: 0.25, green: 0.18, blue: 0.12, alpha: 1))
        c.fill(CGRect(x: 0, y: 0, width: 1200, height: 900))
        c.setFillColor(CGColor(red: 0.97, green: 0.97, blue: 0.95, alpha: 1))
        c.addLines(between: [CGPoint(x: 380, y: 810), CGPoint(x: 860, y: 760), CGPoint(x: 940, y: 110), CGPoint(x: 290, y: 90)])
        c.fillPath()
        c.setFillColor(CGColor(red: 0.1, green: 0.1, blue: 0.1, alpha: 1))
        c.fillEllipse(in: CGRect(x: 410, y: 700, width: 60, height: 60))
        let page = Still.page(in: c.makeImage()!)
        var ok = false
        if let page {
            let r = NSBitmapImageRep(cgImage: page), w = page.width, h = page.height
            func light(_ x: Double, _ y: Double) -> CGFloat { r.colorAt(x: Int(x * Double(w)), y: Int(y * Double(h)))?.usingColorSpace(.deviceRGB)?.brightnessComponent ?? 0 }
            // Paper up to every corner, and the mark where it belongs.
            ok = [(0.03, 0.03), (0.97, 0.03), (0.03, 0.97), (0.97, 0.97), (0.5, 0.5)].allSatisfy { light($0.0, $0.1) > 0.8 }
                && stride(from: 0.05, to: 0.3, by: 0.02).contains { x in stride(from: 0.03, to: 0.25, by: 0.02).contains { light(x, $0) < 0.4 } }
        }
        if !ok { failures += 1 }
        print("\(ok ? "PASS" : "FAIL") a sheet of paper becomes a flat scan: \(page.map { "\($0.width) x \($0.height)" } ?? "none found")")
    }

    /// Even pieces from any microphone, without losing time or loudness, and a quiet voice made louder.
    private static func checkVoice() {
        let shrink = Voice.Shrinker(from: 48000)
        var out: [Data] = []
        for start in stride(from: 0, to: 48000, by: 441) {
            out += shrink.take((start..<min(start + 441, 48000)).map { Float(sin(Double($0) * 2 * .pi * 440 / 48000)) * 0.5 })
        }
        let loud = out.dropFirst().flatMap { d in d.withUnsafeBytes { Array($0.bindMemory(to: Int16.self)) } }.map { abs(Int($0)) }.max() ?? 0
        let ok = out.count == 100 && out.allSatisfy { $0.count == Voice.piece } && (15000...16500).contains(loud)
        if !ok { failures += 1 }
        print("\(ok ? "PASS" : "FAIL") the microphone's sound fits the call: \(out.count) pieces, peak \(loud)")
        let level = Voice.Level()
        var last: Float = 0
        for start in stride(from: 0, to: 48000, by: 480) {
            last = level.take((start..<start + 480).map { Float(sin(Double($0) * 2 * .pi * 440 / 48000)) * 0.08 }).map(abs).max() ?? 0
        }
        let burst = level.take([Float](repeating: 1, count: 480)).map(abs).max() ?? 9, fits = (0.4...0.55).contains(last) && burst <= 1
        if !fits { failures += 1 }
        print("\(fits ? "PASS" : "FAIL") a quiet voice is made louder: \(last), a sudden loud one stays whole: \(burst)")
        // Words of half a second over a noisy room, with as much pause between them.
        let talk = Voice.Level()
        var word: Float = 0, pause: Float = 0
        for i in 0..<600 {
            let speaks = i % 100 < 50
            let heard = talk.take((0..<480).map { n in Float.random(in: -0.02...0.02) + (speaks ? Float(sin(Double(i * 480 + n) * 2 * .pi * 220 / 48000)) * 0.12 : 0) }).map(abs).max() ?? 0
            if i > 300, i % 100 == 40 { word = max(word, heard) }
            if i > 300, i % 100 == 99 { pause = max(pause, heard) }
        }
        let clean = word > 0.35 && pause < 0.04
        if !clean { failures += 1 }
        print("\(clean ? "PASS" : "FAIL") a voice is loud and the room behind it is not: \(word), \(pause)")
    }

    private final class Count: @unchecked Sendable {
        private let lock = NSLock()
        private var n = 0
        func add() { lock.withLock { n += 1 } }
        var value: Int { lock.withLock { n } }
    }

    /// How long this Mac's decoder keeps a picture, fed one at a time as they come from a phone.
    private static func measure(_ file: String) async throws {
        let data = try Data(contentsOf: URL(filePath: CommandLine.arguments[2]).deletingLastPathComponent().appending(path: file))
        let decoder = Decoder(), done = Count()
        decoder.finished = { done.add() }
        decoder.setCodec(.h264)
        var took: [Double] = [], held = 0, sent = 0
        let mark = Data([0, 0, 0, 1])
        var header = Data()
        for p in Decoder.parts(data) {
            // Phones send both halves of the header together.
            if [7, 8].contains(p.first! & 0x1f) { header += mark + p; continue }
            if sent == 0 { decoder.take(.setup, header) }
            sent += 1
            let start = ContinuousClock.now
            decoder.take(sent == 1 ? .key : .delta, mark + p)
            while done.value < sent - held, ContinuousClock.now - start < .milliseconds(sent == 1 ? 2000 : 200) { usleep(100) }
            if done.value < sent - held { held += 1 } else { took.append(Double((ContinuousClock.now - start).components.attoseconds) / 1e15) }
        }
        took.sort()
        print("  \(file): \(sent) pictures, \(held) held back, median \(took.isEmpty ? "none" : String(format: "%.1f ms", took[took.count / 2])), slowest \(String(format: "%.1f ms", took.last ?? 0))")
        await check("pictures are shown at once", seconds: 0) { held == 0 && took.count == sent }
    }

    private static func appWindow(_ phone: Engine, _ seen: Seen) async throws {
        let model = Model.shared, app = model.apps[0]
        model.open(app)
        await check("an app opens on the phone") { seen.take(WireMirrorStart.self).map { $0.app == app.id && $0.stream == 16 && $0.width > 100 } == true }
        phone.send(WireStreamInfo(stream: 16, width: 540, height: 1170))
        await check("its window opens") { model.appWindows[16]?.isOpen == true }
        phone.sendLive(try Data(contentsOf: URL(filePath: CommandLine.arguments[2])), stream: 16, unit: .key)
        await check("its picture shows") { model.appWindows[16]?.decoder.hasPicture == true }
        model.appWindows[16]?.window?.close()
        await check("closing it ends it on the phone") { seen.take(WireStreamStop.self)?.stream == 16 && model.appWindows.isEmpty }
    }

    private static func setupWindow() async throws {
        Windows.showSetup()
        try await saveWindow("7-setup", "Set Up More")
        await check("a failed setup says what to do") { Setup.explain("error: device unauthorized.").contains("allow this Mac") && Setup.explain("adb: no devices/emulators found").contains("cable") }
        Windows.closeSetup()
    }

    private static func fullScreen(_ w: NSWindow, _ name: String) async throws {
        w.makeKeyAndOrderFront(nil)
        if !w.styleMask.contains(.fullScreen) { w.toggleFullScreen(nil) }
        await check("full screen: \(name)") { w.styleMask.contains(.fullScreen) && w.frame.width >= (w.screen?.frame.width ?? 9999) - 1 }
        try await Task.sleep(for: .seconds(1))
        try await saveWindow(name, w.title)
    }

    private static func mirror(_ phone: Engine, _ seen: Seen) async throws {
        let model = Model.shared
        model.mirror.start()
        await check("the screen is asked for") { seen.take(WireMirrorStart.self) != nil }
        phone.send(WireStreamInfo(stream: 1, width: 540, height: 1170))
        await check("the screen window opens") { model.mirror.isOpen }
        phone.sendLive(try Data(contentsOf: URL(filePath: CommandLine.arguments[2])), stream: 1, unit: .key)
        await check("a real picture is decoded") { model.mirror.decoder.hasPicture }
        try await Task.sleep(for: .milliseconds(500))
        guard let w = model.mirror.window, let v = w.contentView else { return }
        let middle = NSPoint(x: v.bounds.midX, y: v.bounds.midY)
        for (type, _) in [(NSEvent.EventType.leftMouseDown, 0), (.leftMouseUp, 1)] {
            let e = NSEvent.mouseEvent(with: type, location: middle, modifierFlags: [], timestamp: 0, windowNumber: w.windowNumber, context: nil, eventNumber: 0, clickCount: 1, pressure: 1)!
            if type == .leftMouseDown { v.mouseDown(with: e) } else { v.mouseUp(with: e) }
        }
        await check("a click lands where it was made") {
            guard let p = seen.take(WirePointer.self) else { return false }
            return p.phase == .down && abs(Int(p.x) - 32767) < 200 && abs(Int(p.y) - 32767) < 200
        }
        (v as? LiveView)?.insertText("નમસ્તે")
        await check("typed text reaches the phone") { seen.take(WireTyped.self)?.text == "નમસ્તે" }
        try await saveWindow("6-screen", w.title)
        try await fullScreen(w, "6-screen-full")
        while seen.take(WirePointer.self) != nil {}
        // The picture is 540 x 1170 in the middle; a quarter of the way into it, and into the black beside it.
        let wide = v.bounds.height * 540 / 1170
        for x in [v.bounds.midX - wide, v.bounds.midX - wide / 4] {
            let e = NSEvent.mouseEvent(with: .leftMouseDown, location: NSPoint(x: x, y: v.bounds.midY), modifierFlags: [], timestamp: 0, windowNumber: w.windowNumber, context: nil, eventNumber: 0, clickCount: 1, pressure: 1)!
            v.mouseDown(with: e)
        }
        await check("in full screen a click lands where it was made, and none beside the picture") {
            guard let p = seen.take(WirePointer.self) else { return false }
            return abs(Int(p.x) - 16383) < 300 && abs(Int(p.y) - 32767) < 300
        }
        w.toggleFullScreen(nil)
        await check("the screen window comes back from full screen") { !w.styleMask.contains(.fullScreen) && !w.isZoomed }
        try await Task.sleep(for: .milliseconds(800))
        if let m = NSApp.windows.first(where: { $0.title == "AnyPhone" && $0.isVisible }) {
            for p in [Page.phone, .messages] {
                Windows.show(p)
                try await fullScreen(m, "9-full-\(p.rawValue)")
            }
            m.toggleFullScreen(nil)
            await check("the main window comes back from full screen") { !m.styleMask.contains(.fullScreen) }
            try await Task.sleep(for: .milliseconds(800))
        }
        NSPasteboard.general.clearContents()
        model.mirror.copy(.photo)
        await check("its picture can be pasted elsewhere") { NSImage(pasteboard: .general).map { $0.size.width > 100 } == true }
        checkScan()
        w.close()
        await check("closing the window stops the phone") { seen.take(WireStreamStop.self)?.stream == 1 }
    }

    /// Shows a view that normally lives in a panel, and takes its picture.
    private static func save(_ name: String, _ view: some View, _ width: CGFloat, _ height: CGFloat) async throws {
        let w = Windows.window(name, NSSize(width: width, height: height), view, resizable: false)
        w.orderFrontRegardless()
        // Pages name their window themselves, once they are drawn.
        try await Task.sleep(for: .milliseconds(500))
        w.title = name
        try await saveWindow(name, name)
        w.close()
    }

    /// The way it looks on screen, taken by macOS itself.
    private static func saveWindow(_ name: String, _ title: String) async throws {
        guard let w = NSApp.windows.first(where: { $0.title == title && $0.isVisible }) ?? NSApp.windows.first(where: { $0.frameAutosaveName == "main" }) else {
            print("  no window for \(name)")
            return
        }
        w.orderFrontRegardless()
        NSApp.activate(ignoringOtherApps: true)
        if w.canBecomeKey { w.makeKey() }
        try await Task.sleep(for: .milliseconds(500))
        let p = Process()
        p.executableURL = URL(filePath: "/usr/sbin/screencapture")
        p.arguments = ["-x", "-o", "-l\(w.windowNumber)", out.appending(path: "mac-\(name).png").path]
        try p.run()
        while p.isRunning { try await Task.sleep(for: .milliseconds(20)) }
    }
}
#endif
