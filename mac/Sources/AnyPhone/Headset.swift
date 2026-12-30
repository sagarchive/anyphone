// mac/Sources/AnyPhone/Headset.swift
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
import Foundation
import Observation

/// Talking here without any setup on the phone: Android hands the sound of calls to Bluetooth headsets,
/// so this Mac is one. macOS refuses that sound on its own radio, hence the stick. It connects only
/// when somebody chose to talk here; a headset that is always connected would take every call.
@MainActor @Observable
final class Headset {
    enum Pairing: Equatable { case no, waiting, compare(UInt32) }

    /// The stick's address, once it works.
    private(set) var address: String?
    private(set) var pairing = Pairing.no
    /// The phone that was paired with it.
    private(set) var phone = UserDefaults.standard.string(forKey: "headsetPhone")
    @ObservationIgnored private(set) var isTalking = false

    @ObservationIgnored private var watch: StickWatch?
    @ObservationIgnored private var stick: Stick?
    @ObservationIgnored private var process: Process?
    private let line = Line()
    private var hasBond = false
    /// Numbers of both sides, whichever comes first.
    @ObservationIgnored private var theirs: UInt32?
    @ObservationIgnored private var limit: Task<Void, Never>?

    /// What goes to the headset's program, from any thread.
    private final class Line: @unchecked Sendable {
        private let queue = DispatchQueue(label: "headset.write", qos: .userInteractive)
        private var to: FileHandle?

        func open(_ h: FileHandle?) { queue.async { self.to = h } }

        func send(_ kind: UInt8, _ body: Data) {
            var frame = Data(capacity: body.count + 3)
            withUnsafeBytes(of: UInt16(body.count + 1).littleEndian) { frame.append(contentsOf: $0) }
            frame.append(kind)
            frame.append(body)
            let whole = frame
            queue.async { try? self.to?.write(contentsOf: whole) }
        }
    }

    var isThere: Bool { address != nil }
    var canTalk: Bool { isThere && hasBond && phone != nil && phone == Model.shared.phone?.id }

    func look() {
        guard watch == nil else { return }
        watch = StickWatch { [weak self] s in MainActor.assumeIsolated { self?.begin(s) } }
    }

    private func begin(_ service: io_service_t) {
        guard stick == nil else { return }
        do {
            let s = try Stick(service, received: { [line] kind, d in line.send(kind.rawValue, d) }, gone: { [weak self] in
                DispatchQueue.main.async { MainActor.assumeIsolated { self?.end() } }
            })
            try run(s)
            stick = s
            s.start()
        } catch {
            NSLog("stick: \(error)")
            Model.shared.problem = "The Bluetooth stick could not be used. Unplug it and plug it in again."
        }
    }

    private func run(_ stick: Stick?) throws {
        let p = Process(), into = Pipe(), from = Pipe()
        p.executableURL = Bundle.main.url(forAuxiliaryExecutable: "anyphone-engine")
        p.arguments = ["headset", Self.file.path, "\(Host.current().localizedName ?? "Mac") Calls"]
        (p.standardInput, p.standardOutput, p.standardError) = (into, from, FileHandle.nullDevice)
        try p.run()
        process = p
        line.open(into.fileHandleForWriting)
        let voice = Model.shared.voice
        let handle = from.fileHandleForReading
        let reader = Thread { [weak self] in
            var part = Data()
            while let d = try? handle.read(upToCount: 4096) ?? nil, !d.isEmpty {
                Stick.cut(&part, d, head: 2) { Int($0[0]) | Int($0[1]) << 8 } to: { whole in
                    let kind = whole[2], body = Data(whole.dropFirst(3))
                    // Sound and packets do not wait for the windows to be drawn.
                    if kind <= 3, let k = Stick.Kind(rawValue: kind) { stick?.send(k, body) } else if kind == UInt8(ascii: "S") { voice.play(body) } else {
                        if kind == UInt8(ascii: "V") || kind == UInt8(ascii: "X") { stick?.voices(kind == UInt8(ascii: "V"), isWide: body.first == 1) }
                        DispatchQueue.main.async { MainActor.assumeIsolated { self?.take(kind, body) } }
                    }
                }
            }
            DispatchQueue.main.async { MainActor.assumeIsolated { self?.end() } }
        }
        reader.name = "headset"
        reader.qualityOfService = .userInteractive
        reader.start()
    }

    private static var file: URL {
        let folder = URL.applicationSupportDirectory.appending(path: "AnyPhone")
        try? FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        return folder.appending(path: "headset")
    }

    nonisolated private func send(_ kind: Character, _ body: Data) { line.send(kind.asciiValue ?? 0, body) }

    private func end() {
        stick?.close()
        process?.terminate()
        (stick, process, address, hasBond) = (nil, nil, nil, false)
        line.open(nil)
        stopPairing()
        if isTalking { silent() }
    }

    // MARK: - Pairing: one question, on the phone

    func pair() {
        guard let address, let p = Model.shared.phone, p.link == .connected else { return }
        (pairing, theirs) = (.waiting, nil)
        send("C", Data([1]))
        Model.shared.send(WireHeadset(address: address, number: nil, problem: nil), to: p.number)
        limit?.cancel()
        limit = Task {
            try? await Task.sleep(for: .seconds(60))
            guard !Task.isCancelled else { return }
            stopPairing()
            Model.shared.problem = "The phone was not paired for calls. Try again, and tap Pair on the phone."
        }
    }

    func stopPairing() {
        limit?.cancel()
        guard pairing != .no else { return }
        pairing = .no
        send("C", Data([0]))
    }

    /// What the phone shows, or why it does not.
    func take(_ h: WireHeadset) {
        guard pairing != .no else { return }
        if let p = h.problem {
            stopPairing()
            Model.shared.problem = p
        }
        theirs = h.number
        compare()
    }

    /// Equal numbers mean that nobody stands between the two. The phone's came over the encrypted link,
    /// so this Mac can compare them by itself.
    private func compare() {
        guard case .compare(let ours) = pairing, let theirs else { return }
        answer(ours == theirs)
    }

    func answer(_ same: Bool) {
        send("Y", Data([same ? 1 : 0]))
        if same { pairing = .waiting } else { stopPairing() }
    }

    func forget() {
        send("F", Data())
        phone = nil
        UserDefaults.standard.removeObject(forKey: "headsetPhone")
    }

    // MARK: - Calls

    enum Want: UInt8 { case nothing, near, voices, answer }

    /// `near` prepares the link while it rings. The phone does not send anything here yet.
    func want(_ w: Want) { if isThere { send("W", Data([w.rawValue])) } }

    /// The microphone, from its own thread.
    var microphone: @Sendable (Data) -> Void { { [line] in line.send(UInt8(ascii: "S"), $0) } }

    private func silent() {
        isTalking = false
        want(.nothing)
        Model.shared.headset(isTalking: false)
    }

    private func take(_ kind: UInt8, _ d: Data) {
        switch kind {
        case UInt8(ascii: "R"): address = String(decoding: d, as: UTF8.self)
        case UInt8(ascii: "N"):
            pairing = .compare(d.withUnsafeBytes { UInt32(littleEndian: $0.loadUnaligned(as: UInt32.self)) })
            compare()
        case UInt8(ascii: "B"):
            // Also says at the start that there is one.
            hasBond = true
            guard pairing != .no else { break }
            phone = Model.shared.phone?.id
            UserDefaults.standard.set(phone, forKey: "headsetPhone")
            limit?.cancel()
            // The phone looks around for a moment before it is done.
            limit = Task {
                try? await Task.sleep(for: .seconds(3))
                if !Task.isCancelled { stopPairing() }
            }
        case UInt8(ascii: "U"):
            phone = nil
            UserDefaults.standard.removeObject(forKey: "headsetPhone")
            Model.shared.problem = "The phone no longer knows this Mac's headset. Set up calls again in Settings."
            Model.shared.headset(isTalking: false)
        case UInt8(ascii: "V"):
            isTalking = true
            Model.shared.headset(isTalking: true)
        case UInt8(ascii: "X"): silent()
        case UInt8(ascii: "P"):
            Model.shared.problem = String(decoding: d, as: UTF8.self)
            if pairing != .no { stopPairing() }
        default: break
        }
    }
}
