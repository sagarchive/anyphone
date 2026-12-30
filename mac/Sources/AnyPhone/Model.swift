// mac/Sources/AnyPhone/Model.swift
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
import AppKit
import AVFoundation
import Observation
import ServiceManagement

/// A paired phone and what is known about it.
struct Phone: Identifiable, Equatable {
    let number: UInt8
    var id: String
    var name: String
    var link: WireLinkState
    var status: WireStatus?
    /// Somebody chose it, here or on the phone; it did not just come into reach.
    var isChosen = false
}

struct Transfer: Identifiable, Equatable {
    let id: UInt64
    var name: String
    var done: UInt64
    var size: UInt64
    var incoming: Bool
}

struct Conversation: Identifiable {
    let id: UInt64
    var messages: [WireSms]
    var last: WireSms? { messages.last }
    var numbers: [String] { messages.last?.with ?? [] }
}

struct ClipItem: Identifiable, Equatable {
    let id = UUID()
    let text: String?
    let image: Data?
    let fromPhone: Bool
    let at = Date()
}

enum Pairing: Equatable {
    case idle
    case showing(code: String, page: String, digits: String)
    case asking(name: String, check: String)
}

/// Everything the windows show. Lives on the main thread; the engine reports from its own.
@MainActor @Observable
final class Model {
    static let shared = Model()

    private(set) var phones: [Phone] = []
    /// The phone whose messages, calls and files are here. One at a time; of the others only the name is kept.
    private(set) var inUse: UInt8?
    /// The phone that was just paired, once it is connected.
    private(set) var joined: UInt8?
    private(set) var notifications: [WireNotification] = []
    /// macOS was told not to show any.
    var areNotificationsOff = false
    /// Settings: a call answered on this Mac is also spoken here.
    private var speaksHere: Bool { extras?.calls == true && UserDefaults.standard.object(forKey: "speakHere") as? Bool ?? true }
    private(set) var conversations: [UInt64: Conversation] = [:]
    private(set) var contacts: [WireContact] = []
    private(set) var calls: [WireCallLogEntry] = []
    private(set) var call: WireCall?
    private(set) var playing: WireNowPlaying?
    private(set) var art: NSImage?
    private(set) var icons: [String: NSImage] = [:]
    @ObservationIgnored private(set) var iconFiles: [String: Data] = [:]
    private(set) var transfers: [Transfer] = []
    private(set) var clips: [ClipItem] = []
    private(set) var results: [UInt64: WireSmsState] = [:]
    /// The phone's microphone is playing through this Mac.
    private(set) var listening = false
    /// The phone rings so that it can be found.
    private(set) var isRinging = false
    /// What the phone can do beyond the ordinary, and whether that is set up.
    private(set) var extras: WireExtras?
    private(set) var apps: [WireApp] = []
    /// The call's voices go through this Mac.
    private(set) var speakingHere = false
    var mutedHere = false { didSet { voice.isMuted = mutedHere } }
    var pairing = Pairing.idle {
        didSet {
            guard case .showing(_, let page, _) = pairing else { return announcer.showsCode(at: nil) }
            announcer.showsCode(at: URL(string: page)?.port)
        }
    }
    var problem: String?
    /// As far as this Mac knows; Android does not report it.
    var torch = false
    /// Half-written messages wait here, each in its conversation.
    var drafts: [UInt64: Draft] = [:]
    /// Files are being held over the window.
    var isDropTarget = false

    @ObservationIgnored private var engine: Engine?
    @ObservationIgnored private var names: [String: WireContact] = [:]
    @ObservationIgnored private var wantedIcons: Set<String> = []
    @ObservationIgnored private var waiting: [UInt64: (any WireRecord) -> Void] = [:]
    @ObservationIgnored private var lastRequest: UInt64 = 0
    @ObservationIgnored private var startedAt = Date.distantPast
    @ObservationIgnored let clipboard = Clipboard()
    @ObservationIgnored let announcer = Announcer()
    @ObservationIgnored let setup = Setup()
    @ObservationIgnored let voice = Voice()
    let beside = Beside()
    let second = SecondDisplay()
    let nearby = Nearby()
    let headset = Headset()
    @ObservationIgnored private(set) var port: UInt16 = 0
    let pages = WebPages()
    let widgets = Widgets()
    @ObservationIgnored private let live = LiveRouter()
    /// Answered or dialled on this Mac, so this is where the user wants to talk.
    @ObservationIgnored private var wantsToSpeakHere = false
    /// A call from an app may ring during a call on the phone.
    @ObservationIgnored private var ongoing: [WireCall] = []
    /// Calls answered, dialled or fetched here. Others leave the notch once somebody talks.
    @ObservationIgnored private var callsOfThisMac: Set<String> = []
    /// The streams with a window open; what the tiles show.
    private(set) var shown: Set<UInt32> = []
    private(set) var appWindows: [UInt32: LiveWindow] = [:]
    @ObservationIgnored lazy var mirror = LiveWindow(stream: 1, title: "Screen")
    @ObservationIgnored lazy var camera = LiveWindow(stream: 3, title: "Camera")

    /// Allowed a moment ago and not connected yet.
    @ObservationIgnored private var isJoining = false
    /// Connect was chosen here and the phone has not answered yet.
    private(set) var calling: UInt8?
    @ObservationIgnored private var lastUsed: UInt8?
    @ObservationIgnored private var leaving: Task<Void, Never>?
    /// What was announced already, so that it is not announced again when the phone comes back.
    @ObservationIgnored private var told: [String: UInt64] = [:]
    /// The latest message when Clear was last chosen.
    private(set) var clearedMs = UInt64(UserDefaults.standard.integer(forKey: "clearedMs"))

    var phone: Phone? { phones.first { $0.number == inUse } ?? phones.first }
    var isConnected: Bool { phones.contains { $0.number == inUse && $0.link == .connected } }

    /// How a phone that is not here is doing, in two words.
    func away(_ p: Phone) -> String { calling == p.number ? "Connecting" : p.link == .parted ? "Disconnected" : "Not reachable" }

    // MARK: - Engine

    func start(home: URL = .applicationSupportDirectory.appending(path: "AnyPhone"), port: Int = 47800) {
        startedAt = .now
        let bundle = Bundle.main
        let program = bundle.url(forAuxiliaryExecutable: "anyphone-engine") ?? bundle.bundleURL.appending(path: "anyphone")
        let apk = bundle.url(forResource: "AnyPhone", withExtension: "apk")?.path ?? ""
        let live = live
        attach(mirror)
        attach(camera)
        for (stream, sound, channels) in [(UInt32(2), mirror.sound, 2), (4, camera.sound, 1)] {
            live.set(stream) { _, data in sound.play(data, channels: channels) }
        }
        live.set(5) { [voice] _, data in voice.play(data) }
        do {
            engine = try Engine(program: program, arguments: [
                "--home", home.appending(path: "engine").path,
                "--downloads", URL.downloadsDirectory.path,
                "--name", Host.current().localizedName ?? "Mac",
                "--listen", String(port), "--apk", apk,
            ], handlers: .init(
                record: { device, r in DispatchQueue.main.async { MainActor.assumeIsolated { self.take(device, r) } } },
                live: { _, stream, unit, data in live.take(stream: stream, unit: unit, data: data) },
                stopped: { DispatchQueue.main.async { MainActor.assumeIsolated { self.restart(home: home, port: port) } } }
            ))
        } catch {
            problem = "The connection engine could not start. Install AnyPhone again."
        }
        clipboard.changed = { [weak self] change in
            self?.engine?.send(change)
            self?.remember(change)
        }
        watchClipboard()
        let screens = NSWorkspace.shared.notificationCenter
        for (name, on) in [(NSWorkspace.screensDidSleepNotification, false), (NSWorkspace.screensDidWakeNotification, true)] {
            screens.addObserver(forName: name, object: nil, queue: .main) { [weak self] _ in
                MainActor.assumeIsolated { self?.isScreenOn = on; self?.watchClipboard() }
            }
        }
        pages.start()
        #if !SELFTEST
        headset.look()
        #endif
        announcer.watchNetwork { [weak self] in self?.send(WireNetworkChanged(), to: 0) }
    }

    @ObservationIgnored private var isScreenOn = true

    private func watchClipboard() { clipboard.watch(every: !isScreenOn ? nil : isConnected ? 0.2 : 1) }

    private func attach(_ w: LiveWindow) {
        let decoder = w.decoder
        live.set(w.stream) { unit, data in decoder.take(unit, data) }
    }

    private func restart(home: URL, port: Int) {
        // Not in a tight loop, should it ever fail at once.
        let wait = max(0, 3 - Date.now.timeIntervalSince(startedAt))
        DispatchQueue.main.asyncAfter(deadline: .now() + wait) { self.start(home: home, port: port) }
    }

    func send<R: WireRecord>(_ r: R) { engine?.send(r) }
    func send<R: WireRecord>(_ r: R, to device: UInt8) { engine?.send(r, to: device) }

    /// A way to the phone for pictures or sound, usable from any thread.
    func liveSender(_ stream: UInt32) -> @Sendable (Unit, Data) -> Void {
        let engine = engine
        return { unit, data in engine?.sendLive(data, stream: stream, unit: unit) }
    }

    /// Sends a request that carries a number, and hands the answer with the same number to `then`.
    func ask<R: WireRecord>(_ make: (UInt64) -> R, then: @escaping (any WireRecord) -> Void) {
        lastRequest += 1
        waiting[lastRequest] = then
        send(make(lastRequest))
    }

    // MARK: - From the phone

    func take(_ device: UInt8, _ record: any WireRecord) {
        // A phone that is on its way out still talks for a moment.
        guard device == 0 || device == inUse || record is WireDevice || record is WireStatus || record is WireUnpaired || record is WireNearbyState || record is WireProblem else { return }
        switch record {
        case let r as WireReady:
            port = r.port
            announcer.start(id: r.id, port: Int32(r.port))
        case let r as WirePairingOffer: pairing = .showing(code: r.code, page: r.page, digits: r.digits)
        case let r as WirePairingRequest: pairing = .asking(name: r.name, check: r.check)
        case let r as WireDevice: update(device, r)
        case let r as WireStatus: if let i = index(device) { phones[i].status = r }
        case let r as WireNotification: add(r)
        case let r as WireRemoved: removeNotification(r.key)
        case let r as WireAppIcon: (icons[r.app], iconFiles[r.app]) = (NSImage(data: r.png), r.png)
        case let r as WireSms: add(r)
        case let r as WireSmsResult: results[r.token] = r.state
        case let r as WireContacts: setContacts(r.all)
        case let r as WireCallLog: calls = r.entries
        case let r as WireCall: update(r)
        case let r as WireNowPlaying: update(r)
        case let r as WireLink: open(r.url)
        case let r as WireClipArrived: clipArrived(r)
        case let r as WireFileProgress: update(r)
        case let r as WireFileDone: done(r)
        case let r as WireListing: waiting.removeValue(forKey: r.request)?(r)
        case let r as WireThumbnail: waiting.removeValue(forKey: r.request)?(r)
        case let r as WireStreamInfo: window(for: r.stream)?.show(r)
        case let r as WireStreamStop: streamStopped(r.stream)
        case let r as WireExtras: update(r)
        case let r as WireApps: apps = r.all
        case let r as WireCallSound: update(r)
        case let r as WireCaptured: waiting.removeValue(forKey: r.request)?(r)
        case let r as WirePage: pages.take(r)
        case let r as WireScreen: beside.screen = r
        case let r as WireShow: show(r.stream)
        case is WireUnpaired:
            problem = "\(phones.first { $0.number == device }?.name ?? "Your phone") removed this Mac. Pair again to use them together."
            drop(device)
        case let r as WireHeadset: headset.take(r)
        case let r as WireNearbyState: if let i = index(device) { nearby.take(r, from: phones[i]) }
        case let r as WireRing: Alarm.shared.set(r.on)
        case let r as WireDisplayReady: second.open(r)
        case let r as WireKeyframeWanted: if r.stream == SecondDisplay.stream { second.keyWanted(linkIsSlow: false) }
        case let r as WireKeyPictureWanted: if r.stream == SecondDisplay.stream { second.keyWanted(linkIsSlow: true) }
        case let r as WirePointer: if r.stream == SecondDisplay.stream { second.pointer(r) }
        case let r as WireScroll: if r.stream == SecondDisplay.stream { second.scroll(r) }
        case let r as WireWidgets: widgets.take(r)
        case let r as WireWidgetPicture: widgets.take(r)
        case let r as WireProblem: problem = r.text
        default: break
        }
    }

    private func index(_ device: UInt8) -> Int? { phones.firstIndex { $0.number == device } }

    private func streamStopped(_ stream: UInt32) {
        switch stream {
        // The phone lost this Mac for a while, which a sleeping Mac does not notice.
        case 0:
            dropped()
            widgets.connected()
        case 4: listening = false
        case SecondDisplay.stream: second.phoneStopped()
        default: window(for: stream)?.phoneStopped()
        }
    }

    /// Asked for on the phone, from its app or its quick settings.
    private func show(_ stream: UInt32) {
        switch stream {
        case 1: mirror.start()
        case 3: camera.start()
        case SecondDisplay.stream: if second.state == .off { second.toggle() }
        default: break
        }
    }

    func windowChanged(_ stream: UInt32, _ isOpen: Bool) {
        if isOpen { shown.insert(stream) } else { shown.remove(stream) }
    }

    func window(for stream: UInt32) -> LiveWindow? {
        switch stream {
        case 1, 2: mirror
        case 3, 4: camera
        default: appWindows[stream]
        }
    }

    // MARK: - Extras

    private func update(_ e: WireExtras) {
        extras = e
        if e.trusted && !e.running { setup.restartHelper() }
        #if !SELFTEST
        // Once, now, instead of in the middle of the first call.
        if e.calls, AVCaptureDevice.authorizationStatus(for: .audio) == .notDetermined {
            AVCaptureDevice.requestAccess(for: .audio) { _ in }
        }
        #endif
    }

    func open(_ app: WireApp) {
        if let w = appWindows.values.first(where: { $0.app?.id == app.id }) { return w.start() }
        guard let stream = (LiveWindow.firstApp..<LiveWindow.firstApp + 8).first(where: { appWindows[$0] == nil }) else {
            problem = "Eight apps at a time is the most."
            return
        }
        let w = LiveWindow(stream: stream, title: app.name, app: app)
        w.closed = { [weak self] in
            self?.live.set(stream, nil)
            self?.appWindows[stream] = nil
        }
        appWindows[stream] = w
        attach(w)
        w.start()
    }

    func wantIcon(_ app: String) {
        if icons[app] == nil && wantedIcons.insert(app).inserted { send(WireIconWanted(app: app)) }
    }

    private func update(_ number: UInt8, _ d: WireDevice) {
        let was = index(number).map { phones[$0].link }
        if let i = index(number) {
            phones[i].link = d.link
            phones[i].name = d.name
            if d.link == .parted { phones[i].isChosen = false } else if was == .parted { phones[i].isChosen = true }
            if number == inUse, was == .connected, d.link != .connected { dropped() }
        } else {
            phones.append(Phone(number: number, id: d.id, name: d.name, link: d.link, isChosen: isJoining))
            if case .asking = pairing { pairing = .idle }
        }
        if calling == number, d.link == .connected || d.link == .parted { calling = nil }
        if number == inUse { d.link == .parted ? clear() : d.link == .connected ? leaving?.cancel() : leave() }
        watchClipboard()
        guard d.link == .connected, was != .connected, let i = index(number) else { return }
        if isJoining { (isJoining, joined) = (false, number) }
        // One at a time: the phone somebody chose stays, the other one waits for its Connect.
        if let other = phones.first(where: { $0.number != number && $0.link == .connected }) {
            guard phones[i].isChosen || joined == number else { return send(WirePart(on: true), to: number) }
            send(WirePart(on: true), to: other.number)
        }
        phones[i].isChosen = false
        use(number)
        problem = nil
        if let i = index(number) { nearby.connected(phones[i]) }
        widgets.connected()
        #if !SELFTEST
        // From the first phone on, this Mac is found without opening anything. Settings can undo it.
        if !UserDefaults.standard.bool(forKey: "loginDecided") {
            UserDefaults.standard.set(true, forKey: "loginDecided")
            try? SMAppService.mainApp.register()
        }
        #endif
    }

    private func use(_ number: UInt8) {
        leaving?.cancel()
        guard inUse != number else { return }
        clear()
        inUse = number
        guard lastUsed != number else { return }
        lastUsed = number
        // What a phone cannot send again waits for it, but not for another one.
        clips.removeAll(where: \.fromPhone)
        (drafts, told) = ([:], [:])
    }

    /// Wi-Fi has gaps. Nothing flickers unless the phone is really gone.
    private func leave() {
        leaving?.cancel()
        leaving = Task {
            try? await Task.sleep(for: .seconds(30))
            if !Task.isCancelled { clear() }
        }
    }

    /// Of a phone that is not connected only its name stays. It sends the rest again.
    private func clear() {
        leaving?.cancel()
        guard inUse != nil else { return }
        inUse = nil
        Notifier.shared.removeAll(notifications.map(\.key))
        (notifications, conversations, contacts, names, calls) = ([], [:], [], [:], [])
        (playing, art, transfers, results, apps) = (nil, nil, [], [:], [])
        (waiting, wantedIcons) = ([:], [])
        widgets.phoneGone()
        Thumbs.shared.phoneGone()
        (Windows.place.conversation, Windows.place.isWriting) = (nil, false)
    }

    /// The phone is out of reach: nothing live can go on.
    private func dropped() {
        mirror.phoneStopped()
        camera.phoneStopped()
        appWindows.values.forEach { $0.phoneStopped() }
        second.phoneStopped()
        beside.screen = nil
        pages.phoneGone()
        Alarm.shared.set(false)
        listening = false
        isRinging = false
        extras = nil
        stopSpeaking()
        (call, ongoing) = (nil, [])
        CallCard.shared.show(nil)
    }

    private func add(_ n: WireNotification) {
        let old = notifications.first { $0.key == n.key }
        notifications.removeAll { $0.key == n.key }
        // Newest first, also right after connecting, when the phone sends all it has at once.
        notifications.insert(n, at: notifications.firstIndex { $0.whenMs <= n.whenMs } ?? notifications.endIndex)
        if notifications.count > 200 { notifications.removeLast() }
        wantIcon(n.app)
        guard told.updateValue(n.whenMs, forKey: n.key) != n.whenMs || old != nil else { return }
        // Progress ticks and other ongoing updates belong in the list, not on top of your work.
        // After a reconnect the phone sends everything again; what was shown is not shown twice.
        guard old == nil || (!n.ongoing && old != n) else { return }
        guard n.picture == nil, iconFiles[n.app] == nil else { return Notifier.shared.show(n) }
        // The first one of an app: its icon is on the way, and a banner cannot be changed later.
        Task {
            for _ in 0..<10 where iconFiles[n.app] == nil { try? await Task.sleep(for: .milliseconds(50)) }
            if notifications.contains(n) { Notifier.shared.show(n) }
        }
    }

    private func removeNotification(_ key: String) {
        notifications.removeAll { $0.key == key }
        Notifier.shared.remove(key)
    }

    func dismiss(_ n: WireNotification) {
        send(WireRemoved(key: n.key))
        removeNotification(n.key)
    }

    func clearLatest() {
        notifications.filter { !$0.ongoing }.forEach(dismiss)
        clearedMs = conversations.values.compactMap { $0.last?.whenMs }.max() ?? clearedMs
        UserDefaults.standard.set(Int(clearedMs), forKey: "clearedMs")
    }

    func act(_ key: String, action: Int, reply: String? = nil) {
        send(WireActed(key: key, action: UInt32(action), reply: reply))
    }

    /// Opens its app on the phone; the phone then shows its screen here.
    func openOnPhone(_ key: String) { act(key, action: 1000) }

    private func add(_ m: WireSms) {
        var c = conversations[m.thread] ?? Conversation(id: m.thread, messages: [])
        if let i = c.messages.firstIndex(where: { $0.id == m.id }) {
            // The list of conversations comes without pictures.
            if m.pictures.isEmpty, !c.messages[i].pictures.isEmpty { return }
            c.messages[i] = m
        } else {
            let i = c.messages.firstIndex { $0.whenMs > m.whenMs } ?? c.messages.endIndex
            c.messages.insert(m, at: i)
        }
        conversations[m.thread] = c
    }

    var sortedConversations: [Conversation] {
        conversations.values.sorted { ($0.last?.whenMs ?? 0) > ($1.last?.whenMs ?? 0) }
    }

    func sendText(_ body: String, to: [String], sim: UInt32?, picture: Data? = nil) {
        send(WireSmsSend(token: UInt64.random(in: 1...UInt64(UInt32.max)), to: to, body: body, sim: sim, picture: picture))
    }

    /// What goes on right now and is worth a word in the menu bar: the newest with a short text or progress.
    var liveNote: String? {
        for n in notifications where n.ongoing {
            if let b = n.brief, !b.isEmpty { return b }
            if let p = n.progress { return "\(p)%" }
        }
        return nil
    }

    // MARK: - Contacts

    /// Numbers are written many ways; the last nine digits are the same in all of them.
    private static func digits(_ number: String) -> String { String(number.filter(\.isNumber).suffix(9)) }

    private func setContacts(_ all: [WireContact]) {
        contacts = all
        names = [:]
        for c in all { for n in c.numbers where Self.digits(n).count >= 5 { names[Self.digits(n)] = c } }
    }

    func contact(_ number: String) -> WireContact? { names[Self.digits(number)] }
    func name(_ number: String) -> String { contact(number)?.name ?? number }

    // MARK: - Calls

    private func update(_ c: WireCall) {
        let over = c.state == .ended || c.state == .missed, at = ongoing.firstIndex { $0.id == c.id }
        let isNew = at.map { ongoing[$0].state != c.state } ?? true
        if over { ongoing.removeAll { $0.id == c.id } } else if let at { ongoing[at] = c } else { ongoing.append(c) }
        call = ongoing.last { $0.state == .ringing } ?? ongoing.last
        if over || c.state == .ringing && isNew { callsOfThisMac.remove(c.id) }
        if over {
            // Only the phone's own calls are ever spoken here.
            if c.id == "phone" {
                wantsToSpeakHere = false
                stopSpeaking()
                headset.want(.nothing)
            }
        } else if usesHeadset {
            if c.state == .ringing, isNew, speaksHere { headset.want(.near) }
            if wantsToSpeakHere, c.state == .dialing || c.state == .active {
                wantsToSpeakHere = false
                talkThroughHeadset()
            }
        } else if wantsToSpeakHere, c.can.contains(.speakOnMac) {
            // As with a phone from the same maker: where you answer is where you talk.
            wantsToSpeakHere = false
            command(.speakOnMac)
        }
        showCall()
        if c.state == .missed { Notifier.shared.missed(c) }
    }

    /// Who talks on the phone has it in the hand, and needs nothing in the notch.
    private func showCall() {
        CallCard.shared.show(call.flatMap { $0.state != .active || speakingHere || callsOfThisMac.contains($0.id) ? $0 : nil })
    }

    func command(_ act: WireCallAct, declineText: String? = nil) {
        guard let call else { return }
        if act == .answer || act == .speakOnMac {
            callsOfThisMac.insert(call.id)
            showCall()
        }
        if usesHeadset {
            switch act {
            case .answer where speaksHere:
                // Android sends the voices to where the call was answered.
                if call.id == "phone" { return talkThroughHeadset(answering: true) }
                wantsToSpeakHere = true
            case .speakOnMac: return talkThroughHeadset()
            case .speakOnPhone: return headset.want(.nothing)
            default: break
            }
        }
        send(WireCallCommand(id: call.id, act: act, declineText: declineText))
        // Only the phone's own calls hand over their sound. Both wishes at once, and the microphone
        // meanwhile: one after the other cost the first two seconds of the call.
        guard act == .answer, call.id == "phone", speaksHere else { return }
        send(WireCallCommand(id: call.id, act: .speakOnMac))
        #if !SELFTEST
        if AVCaptureDevice.authorizationStatus(for: .audio) == .authorized { voice.warm(send: toCall) }
        #endif
    }

    /// The one-time setup carries the voices with less delay, so it comes first where it is there.
    func canSpeakHere(_ c: WireCall) -> Bool { c.can.contains(.speakOnMac) || usesHeadset && c.state == .active && !speakingHere }
    var usesHeadset: Bool { extras?.calls != true && headset.canTalk }

    private func talkThroughHeadset(answering: Bool = false) {
        headset.want(answering ? .answer : .voices)
        #if !SELFTEST
        if AVCaptureDevice.authorizationStatus(for: .audio) == .authorized { voice.warm(send: headset.microphone) }
        #endif
        guard answering else { return }
        // Bluetooth may be off over there. The person calling must not wait for that.
        Task {
            try? await Task.sleep(for: .seconds(5))
            guard let call, call.state == .ringing, !speakingHere else { return }
            headset.want(.nothing)
            voice.stop()
            send(WireCallCommand(id: call.id, act: .answer))
            problem = "Bluetooth did not reach the phone, so you talk on the phone."
        }
    }

    func headset(isTalking: Bool) { update(WireCallSound(onMac: isTalking)) }

    func dial(_ number: String) {
        wantsToSpeakHere = speaksHere
        callsOfThisMac.insert("phone")
        send(WireDial(number: number))
    }

    /// The phone moved the voices here, took them back, or could not.
    private func update(_ s: WireCallSound) {
        if let p = s.problem { problem = p }
        guard s.onMac else { return stopSpeaking() }
        guard !speakingHere else { return }
        speakingHere = true
        #if !SELFTEST
        AVCaptureDevice.requestAccess(for: .audio) { allowed in
            DispatchQueue.main.async { MainActor.assumeIsolated { self.startSpeaking(allowed) } }
        }
        #endif
    }

    private var toCall: @Sendable (Data) -> Void { if headset.isTalking { headset.microphone } else { { [engine] in engine?.sendLive($0, stream: 6, unit: .sound) } } }

    private func startSpeaking(_ allowed: Bool) {
        guard speakingHere else { return }
        do {
            guard allowed else { throw CocoaError(.userCancelled) }
            try voice.start(send: toCall)
        } catch {
            // Without a microphone here, the other person must not be left in silence.
            command(.speakOnPhone)
            problem = allowed ? "This Mac's microphone could not be used, so the call stays on the phone." : "macOS does not let AnyPhone use the microphone. Allow it in System Settings, Privacy and Security, Microphone."
        }
    }

    private func stopSpeaking() {
        // Also when the call never got this far: the microphone may be on already.
        speakingHere = false
        mutedHere = false
        voice.stop()
    }

    // MARK: - Media, links, clipboard, files

    private func update(_ n: WireNowPlaying) {
        if n.title != playing?.title || n.artist != playing?.artist { art = nil }
        if let a = n.art { art = NSImage(data: a) }
        playing = n.title.isEmpty ? nil : n
    }

    func media(_ act: WireMediaAct, value: UInt64 = 0) { send(WireMediaCommand(act: act, value: value)) }

    func toggleRing() {
        isRinging.toggle()
        send(WireRing(on: isRinging))
    }

    func toggleMicrophone() {
        listening.toggle()
        if listening {
            send(WireMicStart(sampleRate: 48000))
        } else {
            send(WireStreamStop(stream: 4))
            camera.sound.stop()
        }
    }

    /// Only web addresses: a phone must not be able to open files or other apps here.
    private func open(_ url: String) {
        guard let u = URL(string: url), u.scheme == "https" || u.scheme == "http" else { return }
        NSWorkspace.shared.open(u)
    }

    private func clipArrived(_ c: WireClipArrived) {
        clipboard.set(c)
        let text = c.format == 0 ? String(data: c.data, encoding: .utf8) : nil
        push(ClipItem(text: text, image: c.format == 0 ? nil : c.data, fromPhone: true))
    }

    private func remember(_ c: WireClipChanged) {
        guard !c.concealed else { return }
        let text = c.format == 0 ? String(data: c.data, encoding: .utf8) : nil
        push(ClipItem(text: text, image: c.format == 0 ? nil : c.data, fromPhone: false))
    }

    private func push(_ item: ClipItem) {
        clips.removeAll { $0.text == item.text && $0.image == item.image }
        clips.insert(item, at: 0)
        if clips.count > 50 { clips.removeLast() }
    }

    func clearClips() { clips = [] }

    func sendFiles(_ urls: [URL]) {
        guard isConnected else { return problem = "Connect a phone first, then send the files again." }
        for u in urls {
            var folder: ObjCBool = false
            FileManager.default.fileExists(atPath: u.path, isDirectory: &folder)
            if folder.boolValue { zipAndSend(u) } else { send(WireSendFile(path: u.path)) }
        }
    }

    /// The other side knows only files, so a folder travels as one archive.
    private func zipAndSend(_ folder: URL) {
        let zip = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString).appending(path: folder.lastPathComponent + ".zip")
        try? FileManager.default.createDirectory(at: zip.deletingLastPathComponent(), withIntermediateDirectories: true)
        let p = Process()
        p.executableURL = URL(filePath: "/usr/bin/ditto")
        p.arguments = ["-c", "-k", "--keepParent", folder.path, zip.path]
        p.terminationHandler = { p in
            let ok = p.terminationStatus == 0
            DispatchQueue.main.async { MainActor.assumeIsolated {
                if ok { self.send(WireSendFile(path: zip.path, deleteAfter: true)) } else { self.problem = "\(folder.lastPathComponent) could not be packed." }
            } }
        }
        try? p.run()
    }

    private func update(_ p: WireFileProgress) {
        let t = Transfer(id: p.id, name: p.name, done: p.done, size: p.size, incoming: p.incoming)
        if let i = transfers.firstIndex(where: { $0.id == p.id }) { transfers[i] = t } else { transfers.append(t) }
    }

    private func done(_ d: WireFileDone) {
        transfers.removeAll { $0.name == d.name && $0.incoming == d.incoming }
        if let e = d.error {
            problem = "\(d.name): \(e)"
        } else if d.incoming {
            // The same mark Safari sets, so macOS checks programs before their first start.
            let mark = "0081;\(String(Int(Date.now.timeIntervalSince1970), radix: 16));AnyPhone;"
            _ = mark.withCString { setxattr(d.path, "com.apple.quarantine", $0, strlen($0), 0, 0) }
            Notifier.shared.received(d)
        }
    }

    // MARK: - Pairing

    func startPairing() {
        (isJoining, joined) = (false, nil)
        send(WireStartPairing(addrs: Announcer.addresses()), to: 0)
    }

    func stopPairing() {
        send(WireStopPairing(), to: 0)
        pairing = .idle
    }

    func answerPairing(_ accept: Bool) {
        isJoining = accept
        send(WireConfirmPairing(accept: accept), to: 0)
        pairing = .idle
    }

    /// Disconnects and stays paired, or connects again. Holds until someone chooses the other, here or on the phone.
    func part(_ p: Phone, _ on: Bool) {
        problem = nil
        calling = on ? nil : p.number
        send(WirePart(on: on), to: p.number)
    }

    func forget(_ p: Phone) {
        if headset.phone == p.id { headset.forget() }
        // Only a phone that is there can be told; the message needs a moment to leave.
        send(WireUnpaired(), to: p.number)
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.3) { self.drop(p.number) }
    }

    private func drop(_ number: UInt8) {
        send(WireForget(), to: number)
        if number == inUse {
            dropped()
            clear()
        }
        if number == lastUsed { lastUsed = nil }
        phones.first { $0.number == number }.map(nearby.forget)
        phones.removeAll { $0.number == number }
        watchClipboard()
    }
}
