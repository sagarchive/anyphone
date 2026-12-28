// mac/Sources/AnyPhone/Engine.swift
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
import Foundation

enum Unit: UInt8 { case delta, key, sound, setup }

/// The shared engine as a child process. Frame: length (4 bytes, little endian), kind, device, body.
final class Engine: @unchecked Sendable {
    static let everyone: UInt8 = 255
    private static let live: UInt8 = 250
    private static let largest = 64 * 1024 * 1024

    /// Called on the engine's own thread.
    struct Handlers: Sendable {
        var record: @Sendable (UInt8, any WireRecord) -> Void
        var live: @Sendable (UInt8, UInt32, Unit, Data) -> Void
        var stopped: @Sendable () -> Void
    }

    private let process = Process()
    private let input = Pipe(), output = Pipe()
    private let writing = DispatchQueue(label: "engine.write")
    private let handlers: Handlers

    init(program: URL, arguments: [String], handlers: Handlers) throws {
        self.handlers = handlers
        // Writing to an engine that has just ended must fail, not end the app.
        signal(SIGPIPE, SIG_IGN)
        process.executableURL = program
        process.arguments = ["serve"] + arguments
        process.standardInput = input
        process.standardOutput = output
        process.standardError = FileHandle.nullDevice
        try process.run()
        let reader = Thread { [self] in read() }
        reader.name = "engine"
        reader.qualityOfService = .userInteractive
        reader.start()
    }

    func send<R: WireRecord>(_ record: R, to device: UInt8 = everyone) {
        write(kind: R.kind, device: device, body: record.encoded())
    }

    func sendLive(_ data: Data, stream: UInt32, unit: Unit, to device: UInt8 = everyone) {
        var body = Data(capacity: data.count + 5)
        withUnsafeBytes(of: stream.littleEndian) { body.append(contentsOf: $0) }
        body.append(unit.rawValue)
        body.append(data)
        write(kind: Self.live, device: device, body: body)
    }

    private func write(kind: UInt8, device: UInt8, body: Data) {
        var frame = Data(capacity: body.count + 6)
        withUnsafeBytes(of: UInt32(body.count + 2).littleEndian) { frame.append(contentsOf: $0) }
        frame.append(kind)
        frame.append(device)
        frame.append(body)
        let whole = frame
        let handle = input.fileHandleForWriting
        // The reader notices when the engine has ended, and reports it once.
        writing.async { try? handle.write(contentsOf: whole) }
    }

    private func read() {
        let handle = output.fileHandleForReading
        do {
            while let head = try exactly(4, from: handle) {
                let length = Int(head.withUnsafeBytes { UInt32(littleEndian: $0.loadUnaligned(as: UInt32.self)) })
                guard (2...Self.largest).contains(length), let frame = try exactly(length, from: handle) else { break }
                take(kind: frame[0], device: frame[1], body: frame.dropFirst(2))
            }
        } catch {
            NSLog("engine: \(error)")
        }
        handlers.stopped()
    }

    private func exactly(_ n: Int, from handle: FileHandle) throws -> Data? {
        var all = Data(capacity: n)
        while all.count < n {
            guard let part = try handle.read(upToCount: n - all.count), !part.isEmpty else { return nil }
            all.append(part)
        }
        return all
    }

    private func take(kind: UInt8, device: UInt8, body: Data) {
        if kind == Self.live {
            guard body.count > 5, let unit = Unit(rawValue: body[body.startIndex + 4]) else { return }
            let stream = body.withUnsafeBytes { UInt32(littleEndian: $0.loadUnaligned(as: UInt32.self)) }
            handlers.live(device, stream, unit, Data(body.dropFirst(5)))
            return
        }
        do {
            if let r = try decodeWire(kind: kind, body) { handlers.record(device, r) }
        } catch {
            NSLog("engine sent an unreadable message of kind \(kind): \(error)")
        }
    }

    func stop() {
        process.terminate()
    }
}
