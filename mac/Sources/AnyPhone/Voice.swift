// mac/Sources/AnyPhone/Voice.swift
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
import AVFoundation
import os

/// The Mac's side of a phone call: its microphone to the phone, the other person's voice to the
/// speakers. macOS itself removes the echo, which only works when both go through one engine.
final class Voice: @unchecked Sendable {
    /// The other person arrives with 16 kHz. This Mac's microphone leaves with 48, which is what the
    /// phone's sound chip works with, so that nothing is lost on the way. One channel, 10 ms at a time.
    static let rate = 16000.0, sent = 48000.0, piece = 960
    private let queue = DispatchQueue(label: "voice", qos: .userInteractive)
    private var engine: AVAudioEngine?
    private var player: AVAudioPlayerNode?
    private var waiting = 0
    private var slack = Slack()
    private var held: [Float]?
    private let heard = OSAllocatedUnfairLock(initialState: [Float]())
    private let muted = OSAllocatedUnfairLock(initialState: false)
    private let format = AVAudioFormat(standardFormatWithSampleRate: Voice.rate, channels: 1)!

    var isMuted: Bool {
        get { muted.withLock { $0 } }
        set { muted.withLock { $0 = newValue } }
    }

    /// `send` gets the microphone's sound, piece by piece.
    func start(send: @escaping @Sendable (Data) -> Void) throws {
        try queue.sync { try begin(send) }
    }

    /// Starting the microphone takes a while: this does it while the call is still being answered.
    func warm(send: @escaping @Sendable (Data) -> Void) {
        queue.async { try? self.begin(send) }
    }

    private func begin(_ send: @escaping @Sendable (Data) -> Void) throws {
        guard engine == nil else { return }
        let e = AVAudioEngine(), p = AVAudioPlayerNode()
        try e.inputNode.setVoiceProcessingEnabled(true)
        // Music goes on quietly instead of stopping.
        e.inputNode.voiceProcessingOtherAudioDuckingConfiguration = .init(enableAdvancedDucking: true, duckingLevel: .min)
        e.attach(p)
        e.connect(p, to: e.mainMixerNode, format: format)
        let from = e.inputNode.outputFormat(forBus: 0)
        let shrink = Shrinker(from: from.sampleRate), level = Level()
        // A tap would collect a tenth of a second first; this gets each hundredth as it comes.
        let sink = AVAudioSinkNode { [heard, muted, queue] _, count, list in
            let first = UnsafeMutableAudioBufferListPointer(UnsafeMutablePointer(mutating: list))[0]
            guard let raw = first.mData else { return noErr }
            let samples = raw.assumingMemoryBound(to: Float.self), step = Int(first.mNumberChannels)
            let quiet = muted.withLock { $0 }
            heard.withLock { all in
                for i in 0..<Int(count) { all.append(quiet ? 0 : samples[i * step]) }
            }
            queue.async {
                let new = heard.withLock { all in
                    defer { all.removeAll(keepingCapacity: true) }
                    return all
                }
                shrink.take(level.take(new)).forEach(send)
            }
            return noErr
        }
        e.attach(sink)
        e.connect(e.inputNode, to: sink, format: from)
        e.prepare()
        try e.start()
        p.play()
        (engine, player, waiting, slack, held) = (e, p, 0, Slack(), nil)
    }

    /// The other person.
    func play(_ data: Data) {
        queue.async { [self] in
            guard let player, waiting < 15 else { return }
            var new = data.withUnsafeBytes { $0.bindMemory(to: Int16.self).map { Float(Int16(littleEndian: $0)) / 32768 } }
            if let old = held {
                held = nil
                if old.count == new.count { new = Slack.blend(old, new) }
            } else if slack.isTooMuch(waiting) {
                held = new
                return
            }
            guard let b = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(new.count)), let out = b.floatChannelData else { return }
            b.frameLength = b.frameCapacity
            out[0].update(from: new, count: new.count)
            // Ran dry, or just began: the gap itself has made most of the delay that is needed.
            if waiting == 0, let pause = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(Voice.rate * 0.02)), let quiet = pause.floatChannelData {
                pause.frameLength = pause.frameCapacity
                quiet[0].update(repeating: 0, count: Int(pause.frameLength))
                player.scheduleBuffer(pause)
            }
            waiting += 1
            player.scheduleBuffer(b) { [weak self] in self?.queue.async { self?.waiting -= 1 } }
        }
    }

    func stop() {
        queue.sync {
            player?.stop()
            engine?.stop()
            (engine, player) = (nil, nil)
            heard.withLock { $0.removeAll() }
            isMuted = false
        }
    }

    /// Finds out how much of the delay was never used, as `Slack.java` does on the phone: what still
    /// waits at the emptiest moment of a while is not needed, apart from one piece that plays.
    struct Slack {
        private var least = Int.max, seen = 0, look = 200, extra = 0

        /// Asked once for every piece that arrives. True: put this one and the next into the time of one.
        mutating func isTooMuch(_ waiting: Int) -> Bool {
            // Too hasty before: take longer to decide next time.
            if waiting == 0 { (look, extra) = (min(3200, look * 2), 0) }
            least = min(least, waiting)
            seen += 1
            if seen >= look { (extra, least, seen) = (max(0, least - 1), .max, 0) }
            guard extra > 0 else { return false }
            extra -= 1
            return true
        }

        static func blend(_ a: [Float], _ b: [Float]) -> [Float] {
            a.indices.map { i in
                let t = Float(i) / Float(a.count)
                return a[i] * (1 - t) + b[i] * t
            }
        }
    }

    /// Any sample rate to 48 kHz, cut into even pieces. Most microphones have that rate already, and
    /// then nothing is changed. Higher ones are averaged over each step, lower ones joined by lines.
    final class Shrinker: @unchecked Sendable {
        private let step: Double
        private var left: [Float] = [], out = Data(), at = 0.0

        init(from rate: Double) { step = rate / Voice.sent }

        func take(_ new: [Float]) -> [Data] {
            left += new
            while true {
                let from = Int(at), part = Float(at - Double(from)), value: Float
                if step > 1 {
                    let to = Int(at + step)
                    guard to <= left.count else { break }
                    value = left[from..<to].reduce(0, +) / Float(to - from)
                } else {
                    guard from + (part > 0 ? 1 : 0) < left.count else { break }
                    value = part > 0 ? left[from] * (1 - part) + left[from + 1] * part : left[from]
                }
                withUnsafeBytes(of: Int16(max(-1, min(1, value)) * 32767).littleEndian) { out.append(contentsOf: $0) }
                at += step
            }
            left.removeFirst(min(left.count, Int(at)))
            at -= Double(Int(at))
            var pieces: [Data] = []
            while out.count >= Voice.piece {
                pieces.append(Data(out.prefix(Voice.piece)))
                out = Data(out.dropFirst(Voice.piece))
            }
            return pieces
        }
    }

    /// Brings a voice that is far from the microphone up to the loudness of a phone held to the ear,
    /// and the room behind it down. The room is what stays when nobody speaks: it is measured all
    /// the time, and only what stands well above it counts as a voice.
    final class Level: @unchecked Sendable {
        private var gain: Float = 1, room: Float = 0.01, open: Float = 1
        /// Samples since the last voice. A third of a second passes before the end of a word is one.
        private var since = 0

        func take(_ s: [Float]) -> [Float] {
            guard !s.isEmpty else { return s }
            let peak = s.reduce(0) { max($0, abs($1)) }
            // Quick to find the quiet between words, slow to take a long word for the room.
            room = peak < room ? max(0.0005, peak) : room * (1 + 0.3 * Float(s.count) / 48000)
            since = peak > max(0.01, room * 4) ? 0 : since + s.count
            let speaks = since < 16000
            if since == 0 {
                let wanted = min(6, max(1, 0.5 / peak))
                gain += (wanted - gain) * (wanted < gain ? 0.5 : 0.05)
            }
            // Within the piece, so that neither end of a word clicks. Never all the way to silence,
            // which would sound like a lost call.
            let from = gain * open
            open += ((speaks ? 1 : 0.1) - open) * (speaks ? 0.6 : 0.06)
            let step = (gain * open - from) / Float(s.count)
            return s.enumerated().map { i, x in
                let y = abs(x * (from + step * Float(i)))
                // Bends instead of breaking, if a word is suddenly loud.
                return (y < 0.7 ? y : 0.7 + 0.3 * tanh((y - 0.7) / 0.3)) * (x < 0 ? -1 : 1)
            }
        }
    }
}
