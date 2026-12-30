// mac/Sources/AnyPhone/Stick.swift
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
import Foundation
import IOKit
import IOUSBHost

/// A USB Bluetooth stick as a bare radio: packets in, packets out. macOS has no driver for these any
/// more, so nothing else wants it. Everything runs on one queue.
final class Stick: @unchecked Sendable {
    enum Kind: UInt8 { case command = 1, data, voice, event }

    let queue = DispatchQueue(label: "stick", qos: .userInteractive)
    private let device: IOUSBHostDevice
    private let main: IOUSBHostInterface
    private let sound: IOUSBHostInterface?
    private let events: IOUSBHostPipe, dataIn: IOUSBHostPipe, dataOut: IOUSBHostPipe
    private var soundOut: IOUSBHostPipe?
    /// Counts up whenever the sound's way changes, so that late answers of the old one are recognized.
    private var turn = 0
    private var partEvent = Data(), partData = Data(), partVoice = Data()
    private var isOver = false
    private let received: @Sendable (Kind, Data) -> Void
    private let gone: @Sendable () -> Void

    init(_ service: io_service_t, received: @escaping @Sendable (Kind, Data) -> Void, gone: @escaping @Sendable () -> Void) throws {
        (self.received, self.gone) = (received, gone)
        device = try IOUSBHostDevice(__ioService: service, options: [], queue: queue, interestHandler: nil)
        try device.__configure(withValue: 1, matchInterfaces: true)
        var found: [UInt8: io_service_t] = [:]
        // The interfaces appear a moment after the choice.
        for _ in 0..<40 where found.count < 2 {
            var all: io_iterator_t = 0
            if IORegistryEntryGetChildIterator(service, kIOServicePlane, &all) == KERN_SUCCESS {
                while case let s = IOIteratorNext(all), s != 0 {
                    guard let n = IORegistryEntryCreateCFProperty(s, "bInterfaceNumber" as CFString, nil, 0)?.takeRetainedValue() as? UInt8, found[n] == nil else { IOObjectRelease(s); continue }
                    found[n] = s
                }
                IOObjectRelease(all)
            }
            if found.count < 2 { usleep(25000) }
        }
        defer { found.values.forEach { IOObjectRelease($0) } }
        guard let first = found[0] else { throw CocoaError(.fileNoSuchFile) }
        main = try IOUSBHostInterface(__ioService: first, options: [], queue: queue, interestHandler: nil)
        if let second = found[1] {
            sound = try IOUSBHostInterface(__ioService: second, options: [], queue: queue, interestHandler: nil)
        } else {
            sound = nil
        }
        events = try main.copyPipe(withAddress: 0x81)
        dataIn = try main.copyPipe(withAddress: 0x82)
        dataOut = try main.copyPipe(withAddress: 0x02)
    }

    func start() {
        queue.async { [self] in
            // More than one waits at a time, or packets of a call would be held up.
            for _ in 0..<2 {
                listen(events, .event)
                listen(dataIn, .data)
            }
        }
    }

    private func listen(_ pipe: IOUSBHostPipe, _ kind: Kind) {
        guard !isOver, let room = try? main.ioData(withCapacity: kind == .event ? 64 : 1028) else { return }
        do {
            try pipe.enqueueIORequest(with: room, completionTimeout: 0) { [weak self] status, count in
                guard let self, !isOver else { return }
                guard status == kIOReturnSuccess else { return over() }
                take(Data(bytes: room.bytes, count: count), kind)
                listen(pipe, kind)
            }
        } catch { over() }
    }

    private func over() {
        guard !isOver else { return }
        isOver = true
        gone()
    }

    /// USB cuts long packets; their own length says when one is whole.
    private func take(_ d: Data, _ kind: Kind) {
        switch kind {
        case .event: Self.cut(&partEvent, d, head: 2) { Int($0[1]) } to: { received(.event, $0) }
        case .data: Self.cut(&partData, d, head: 4) { Int($0[2]) | Int($0[3]) << 8 } to: { received(.data, $0) }
        default: Self.cut(&partVoice, d, head: 3) { Int($0[2]) } to: { received(.voice, $0) }
        }
    }

    static func cut(_ part: inout Data, _ new: Data, head: Int, length: ([UInt8]) -> Int, to: (Data) -> Void) {
        part.append(new)
        while part.count >= head {
            let whole = head + length([UInt8](part.prefix(head)))
            guard part.count >= whole else { return }
            to(Data(part.prefix(whole)))
            part = Data(part.dropFirst(whole))
        }
    }

    func send(_ kind: Kind, _ d: Data) {
        queue.async { [self] in
            guard !isOver else { return }
            do {
                switch kind {
                case .command:
                    let body = try device.ioData(withCapacity: d.count)
                    body.replaceBytes(in: NSRange(location: 0, length: d.count), withBytes: [UInt8](d))
                    let ask = IOUSBDeviceRequest(bmRequestType: 0x20, bRequest: 0, wValue: 0, wIndex: 0, wLength: UInt16(d.count))
                    try device.__send(ask, data: body, bytesTransferred: nil, completionTimeout: 2)
                case .data:
                    let body = try main.ioData(withCapacity: d.count)
                    body.replaceBytes(in: NSRange(location: 0, length: d.count), withBytes: [UInt8](d))
                    try dataOut.enqueueIORequest(with: body, completionTimeout: 0) { _, _ in _ = body }
                case .voice: try say(d)
                case .event: break
                }
            } catch { over() }
        }
    }

    // MARK: - Sound, a little every millisecond

    /// Reserves the bandwidth: which of the stick's settings depends on how the voices are coded.
    func voices(_ on: Bool, isWide: Bool) {
        queue.async { [self] in
            guard let sound, !isOver else { return }
            turn += 1
            (soundOut, partVoice) = (nil, Data())
            do {
                guard on else { return try sound.selectAlternateSetting(0) }
                // Wide band: one whole packet at a time if the stick can, otherwise in slices of nine bytes.
                if isWide { do { try sound.selectAlternateSetting(6) } catch { try sound.selectAlternateSetting(1) } } else { try sound.selectAlternateSetting(2) }
                let back = try sound.copyPipe(withAddress: 0x83)
                soundOut = try sound.copyPipe(withAddress: 0x03)
                for _ in 0..<4 { hear(back, turn) }
            } catch { NSLog("stick, voices: \(error)") }
        }
    }

    private static func size(_ pipe: IOUSBHostPipe) -> Int { Int(pipe.descriptors.pointee.descriptor.wMaxPacketSize & 0x7ff) }

    private func hear(_ pipe: IOUSBHostPipe, _ now: Int) {
        let size = Self.size(pipe), count = 4
        guard now == turn, !isOver, let sound, let room = try? sound.ioData(withCapacity: size * count) else { return }
        let list = Self.list(count) { ($0 * size, size) }
        do {
            try pipe.enqueueIORequest(with: room, transactionList: list, transactionListCount: count, firstFrameNumber: 0, options: []) { [weak self] status, all in
                defer { list.deallocate() }
                guard let self, now == turn, !isOver, status != kIOReturnAborted else { return }
                for i in 0..<count where all[i].completeCount > 0 {
                    take(Data(bytes: room.bytes + i * size, count: Int(all[i].completeCount)), .voice)
                }
                hear(pipe, now)
            }
        } catch {
            list.deallocate()
            NSLog("stick, hearing: \(error)")
        }
    }

    private func say(_ d: Data) throws {
        guard let soundOut, let sound else { return }
        let size = Self.size(soundOut), count = (d.count + size - 1) / size
        let body = try sound.ioData(withCapacity: d.count)
        body.replaceBytes(in: NSRange(location: 0, length: d.count), withBytes: [UInt8](d))
        let list = Self.list(count) { ($0 * size, min(size, d.count - $0 * size)) }
        do {
            try soundOut.enqueueIORequest(with: body, transactionList: list, transactionListCount: count, firstFrameNumber: 0, options: []) { _, _ in
                _ = body
                list.deallocate()
            }
        } catch {
            // One lost piece of sound is no reason to end the call.
            list.deallocate()
        }
    }

    private static func list(_ n: Int, _ part: (Int) -> (Int, Int)) -> UnsafeMutablePointer<IOUSBHostIsochronousTransaction> {
        let all = UnsafeMutablePointer<IOUSBHostIsochronousTransaction>.allocate(capacity: n)
        for i in 0..<n {
            var t = IOUSBHostIsochronousTransaction()
            (t.offset, t.requestCount) = (UInt32(part(i).0), UInt32(part(i).1))
            all[i] = t
        }
        return all
    }

    func close() {
        queue.sync {
            isOver = true
            turn += 1
            sound?.destroy()
            main.destroy()
            device.destroy()
        }
    }
}

/// Watches the USB ports for a Bluetooth radio. Costs nothing while there is none.
final class StickWatch {
    private let port = IONotificationPortCreate(kIOMainPortDefault)
    private var all: io_iterator_t = 0
    private let found: (io_service_t) -> Void

    init(_ found: @escaping (io_service_t) -> Void) {
        self.found = found
        IONotificationPortSetDispatchQueue(port, .main)
        guard let what = IOServiceMatching("IOUSBHostDevice") as NSMutableDictionary? else { return }
        // Wireless controller, radio, Bluetooth.
        (what["bDeviceClass"], what["bDeviceSubClass"], what["bDeviceProtocol"]) = (0xe0, 1, 1)
        let me = Unmanaged.passUnretained(self).toOpaque()
        IOServiceAddMatchingNotification(port, kIOFirstMatchNotification, what, { me, all in
            guard let me else { return }
            Unmanaged<StickWatch>.fromOpaque(me).takeUnretainedValue().next(all)
        }, me, &all)
        next(all)
    }

    private func next(_ all: io_iterator_t) {
        while case let s = IOIteratorNext(all), s != 0 {
            found(s)
            IOObjectRelease(s)
        }
    }
}
