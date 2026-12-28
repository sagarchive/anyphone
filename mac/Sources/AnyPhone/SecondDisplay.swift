// mac/Sources/AnyPhone/SecondDisplay.swift
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
import AppKit
import os
import CoreMedia
import Observation
import ScreenCaptureKit
import VideoToolbox

/// The phone as another display of this Mac: a display in memory, filmed by macOS, sent as video.
@MainActor @Observable
final class SecondDisplay {
    nonisolated static let stream: UInt32 = 7
    enum State: Equatable { case off, waiting, on }

    private(set) var state = State.off
    @ObservationIgnored private var display: VirtualDisplay?
    @ObservationIgnored private var film: SCStream?
    @ObservationIgnored private var encoder: DisplayEncoder?
    @ObservationIgnored private let hand = RemoteHand()
    @ObservationIgnored private var start: Task<Void, Never>?

    func toggle() {
        if state != .off { return stop() }
        guard CGPreflightScreenCaptureAccess() || CGRequestScreenCaptureAccess() else {
            Model.shared.problem = "Allow AnyPhone in System Settings, Privacy & Security, Screen & System Audio Recording. macOS needs that to send the new display to the phone."
            return
        }
        state = .waiting
        Model.shared.send(WireDisplayWanted(on: true))
    }

    /// The phone's screen is ready, or turned and has another size now.
    func open(_ r: WireDisplayReady) {
        close()
        guard r.width >= 320, r.height >= 240, r.width <= 4096, r.height <= 4096 else { return fail("The phone reported an impossible size.") }
        let fps = Int(min(max(r.fps, 30), 120))
        guard let d = add(r, fps) else {
            return fail("macOS did not let AnyPhone add a display. Quit AnyPhone, open it again and try once more.")
        }
        guard let e = DisplayEncoder(width: Int(r.width), height: Int(r.height), fps: fps, out: Model.shared.liveSender(Self.stream)) else {
            return fail("This Mac's video encoder is not available.")
        }
        (display, encoder) = (d, e)
        hand.display = d.id
        start = Task { await film(e, r, fps) }
    }

    private static let serial = "displaySerial"

    private func add(_ r: WireDisplayReady, _ fps: Int) -> VirtualDisplay? {
        VirtualDisplay(name: Model.shared.phone?.name ?? "Phone", width: Int(r.width), height: Int(r.height), dpi: Int(r.dpi), fps: fps,
                       serial: max(1, UserDefaults.standard.integer(forKey: Self.serial)))
    }

    /// Once disconnected in macOS's own display settings, a display is remembered as such: macOS adds it and leaves it
    /// off, every time. Asked for again here, it is wanted, so it comes back as one that macOS has not met.
    private func online(_ r: WireDisplayReady, _ fps: Int) async -> CGDirectDisplayID? {
        for i in 0..<4 {
            for _ in 0..<15 {
                guard !Task.isCancelled, let d = display else { return nil }
                if d.isOnline { return d.id }
                try? await Task.sleep(for: .milliseconds(100))
            }
            guard !Task.isCancelled, i < 3 else { return nil }
            UserDefaults.standard.set(max(1, UserDefaults.standard.integer(forKey: Self.serial)) + 1, forKey: Self.serial)
            display = nil
            display = add(r, fps)
            hand.display = display?.id ?? 0
        }
        return nil
    }

    private func film(_ e: DisplayEncoder, _ r: WireDisplayReady, _ fps: Int) async {
        let off = "macOS keeps the new display switched off. Look in System Settings, Displays, then try again."
        guard let id = await online(r, fps) else {
            if !Task.isCancelled { fail(off) }
            return
        }
        do {
            // macOS needs a moment before it lists a new display.
            var found: SCDisplay?
            for _ in 0..<40 where found == nil {
                found = try await SCShareableContent.excludingDesktopWindows(false, onScreenWindowsOnly: false).displays.first { $0.displayID == id }
                if found == nil { try await Task.sleep(for: .milliseconds(100)) }
            }
            guard !Task.isCancelled else { return }
            guard let found else { return fail(off) }
            for _ in 0..<10 where display?.preferSharp() == false { try await Task.sleep(for: .milliseconds(100)) }
            let c = SCStreamConfiguration()
            (c.width, c.height) = (Int(r.width), Int(r.height))
            c.minimumFrameInterval = CMTime(value: 1, timescale: CMTimeScale(fps))
            c.pixelFormat = kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
            c.colorSpaceName = CGColorSpace.itur_709
            c.showsCursor = true
            c.queueDepth = 4
            let s = SCStream(filter: SCContentFilter(display: found, excludingWindows: []), configuration: c, delegate: e)
            try s.addStreamOutput(e, type: .screen, sampleHandlerQueue: e.queue)
            try await s.startCapture()
            guard display?.id == id else { return try await s.stopCapture() }
            film = s
            state = .on
        } catch {
            fail("macOS did not let AnyPhone film the new display. Check Screen & System Audio Recording in System Settings, Privacy & Security.")
        }
    }

    private func fail(_ why: String) {
        Model.shared.problem = why
        stop()
    }

    func stop() {
        guard state != .off || display != nil else { return }
        close()
        state = .off
        Model.shared.send(WireStreamStop(stream: Self.stream))
    }

    /// The phone left, or is out of reach.
    func phoneStopped() {
        close()
        state = .off
    }

    private func close() {
        start?.cancel()
        if let film { Task { try? await film.stopCapture() } }
        encoder?.stop()
        hand.letGo()
        // Windows on it move back to the Mac's own screen.
        (film, encoder, display, start) = (nil, nil, nil, nil)
    }

    func keyWanted(linkIsSlow: Bool) { encoder?.keyWanted(linkIsSlow: linkIsSlow) }
    func pointer(_ p: WirePointer) { hand.pointer(p) }
    func scroll(_ s: WireScroll) { hand.scroll(s) }
    /// For the tests.
    var bounds: CGRect? { display?.bounds }
    var id: CGDirectDisplayID? { display?.id }
    var modes: String { (display?.modes ?? []).map { "\($0.width)x\($0.height)/\($0.pixelWidth)x\($0.pixelHeight)@\(Int($0.refreshRate))" }.joined(separator: " ") }
}

/// Turns touches on the phone into this Mac's mouse, on the phone's display only.
@MainActor
final class RemoteHand {
    var display: CGDirectDisplayID = 0
    private var isDown = false
    private var clicks = 0, lastDown = Date.distantPast, lastPlace = CGPoint.zero
    private var glide: Task<Void, Never>?
    /// This touch only stopped the page.
    private var isCaught = false
    #if SELFTEST
    var caught: ((CGEvent) -> Void)?
    #endif

    private func isAllowed() -> Bool {
        #if SELFTEST
        if caught != nil { return true }
        #endif
        return AXIsProcessTrusted()
    }

    private func out(_ e: CGEvent?) {
        #if SELFTEST
        if let caught { return e.map(caught) ?? () }
        #endif
        e?.post(tap: .cghidEventTap)
    }

    private func place(_ x: UInt16, _ y: UInt16) -> CGPoint {
        let b = CGDisplayBounds(display)
        return CGPoint(x: b.minX + CGFloat(x) / 65535 * (b.width - 1), y: b.minY + CGFloat(y) / 65535 * (b.height - 1))
    }

    func pointer(_ p: WirePointer) {
        guard display != 0 else { return }
        guard isAllowed() else {
            if p.phase == .down { Model.shared.problem = "To use the second display by touch, allow AnyPhone in System Settings, Privacy & Security, Accessibility." }
            return
        }
        let at = place(p.x, p.y), isRight = p.buttons == 2
        if p.phase == .hover {
            isCaught = glide != nil
            stopGliding()
        } else if isCaught { return }
        switch p.phase {
        case .hover: post(.mouseMoved, at)
        case .down:
            let isNear = hypot(at.x - lastPlace.x, at.y - lastPlace.y) < 12
            clicks = isNear && Date.now.timeIntervalSince(lastDown) < NSEvent.doubleClickInterval ? clicks + 1 : 1
            (lastDown, lastPlace, isDown) = (.now, at, !isRight)
            post(isRight ? .rightMouseDown : .leftMouseDown, at, isRight ? .right : .left)
        case .move: post(isDown ? .leftMouseDragged : .mouseMoved, at)
        case .up, .cancel:
            post(isRight ? .rightMouseUp : .leftMouseUp, at, isRight ? .right : .left)
            isDown = false
        }
    }

    private func post(_ type: CGEventType, _ at: CGPoint, _ button: CGMouseButton = .left) {
        let e = CGEvent(mouseEventSource: nil, mouseType: type, mouseCursorPosition: at, mouseButton: button)
        if type != .mouseMoved { e?.setIntegerValueField(.mouseEventClickState, value: Int64(clicks)) }
        out(e)
    }

    /// The content follows the fingers, as on the phone itself. Half, because the phone counts pixels.
    func scroll(_ s: WireScroll) {
        guard display != 0, isAllowed() else { return }
        if let z = s.zoom { return zoom(Double(z) / 10000, s.stage ?? .move) }
        switch s.stage {
        case nil: wheel(s.dx / 2, s.dy / 2)
        case .begin:
            stopGliding()
            rest = .zero
            fingers(s, .began)
        case .move: fingers(s, .changed)
        case .lift:
            wheel(0, 0, phase: .ended)
            startGliding(CGVector(dx: Double(s.speedX ?? 0) / 2, dy: Double(s.speedY ?? 0) / 2))
        }
    }

    /// Half pixels that were not sent yet.
    private var rest = CGVector.zero

    private func whole(_ dx: Double, _ dy: Double) -> (Int32, Int32) {
        rest.dx += dx
        rest.dy += dy
        let x = rest.dx.rounded(.towardZero), y = rest.dy.rounded(.towardZero)
        rest.dx -= x
        rest.dy -= y
        return (Int32(x), Int32(y))
    }

    private func fingers(_ s: WireScroll, _ phase: CGScrollPhase) {
        let (x, y) = whole(Double(s.dx) / 2, Double(s.dy) / 2)
        if phase == .began || x != 0 || y != 0 { wheel(x, y, phase: phase) }
    }

    private func wheel(_ dx: Int32, _ dy: Int32, phase: CGScrollPhase? = nil, momentum: CGMomentumScrollPhase = .none) {
        let e = CGEvent(scrollWheelEvent2Source: nil, units: .pixel, wheelCount: 2, wheel1: dy, wheel2: dx, wheel3: 0)
        if phase != nil || momentum != .none { e?.setIntegerValueField(.scrollWheelEventIsContinuous, value: 1) }
        if let phase { e?.setIntegerValueField(.scrollWheelEventScrollPhase, value: Int64(phase.rawValue)) }
        e?.setIntegerValueField(.scrollWheelEventMomentumPhase, value: Int64(momentum.rawValue))
        out(e)
    }

    /// The Mac glides by itself, so that no hiccup of the Wi-Fi shows in it.
    private func startGliding(_ start: CGVector) {
        stopGliding()
        guard hypot(start.dx, start.dy) > 60 else { return }
        rest = .zero
        glide = Task { [weak self] in
            var v = start, last = ContinuousClock.now, isFirst = true
            while hypot(v.dx, v.dy) > 12 {
                try? await Task.sleep(for: .milliseconds(8), tolerance: .zero)
                guard !Task.isCancelled, let self else { return }
                // The mouse has gone to another display: do not scroll what is there.
                if let at = CGEvent(source: nil)?.location, !CGDisplayBounds(self.display).contains(at) { break }
                let now = ContinuousClock.now, t = Double((now - last).components.attoseconds) / 1e18
                last = now
                let (x, y) = self.whole(v.dx * t, v.dy * t)
                if x != 0 || y != 0 {
                    self.wheel(x, y, momentum: isFirst ? .begin : .continuous)
                    isFirst = false
                }
                // Slows to a third in this many seconds: close to a trackpad, judged by eye.
                let slower = exp(-t / 0.4)
                v = CGVector(dx: v.dx * slower, dy: v.dy * slower)
            }
            self?.stopGliding()
        }
    }

    private func stopGliding() {
        guard let g = glide else { return }
        g.cancel()
        glide = nil
        wheel(0, 0, momentum: .end)
    }

    /// macOS has no public call for a pinch. These are the fields its own trackpad events carry
    /// (type 29, subtype 8); where a later macOS ignores them, nothing happens.
    private func zoom(_ by: Double, _ stage: WireTouchStage) {
        stopGliding()
        func pinch(_ by: Double, _ phase: Int64) {
            guard let e = CGEvent(source: nil), let type = CGEventType(rawValue: 29), let kind = CGEventField(rawValue: 110),
                  let amount = CGEventField(rawValue: 113), let state = CGEventField(rawValue: 132) else { return }
            e.type = type
            e.setIntegerValueField(kind, value: 8)
            e.setDoubleValueField(amount, value: by)
            e.setIntegerValueField(state, value: phase)
            out(e)
        }
        switch stage {
        case .begin:
            pinch(0, 1)
            pinch(by, 2)
        case .move: pinch(by, 2)
        case .lift: pinch(0, 4)
        }
    }

    /// A button must not stay pressed because the phone went away.
    func letGo() {
        stopGliding()
        if isDown, let at = CGEvent(source: nil)?.location { post(.leftMouseUp, at) }
        (isDown, display) = (false, 0)
    }
}

/// The Mac's own hardware encoder, with the same rule as on the phone: never more than two pictures
/// inside, always the newest next.
final class DisplayEncoder: NSObject, SCStreamOutput, SCStreamDelegate, @unchecked Sendable {
    let queue = DispatchQueue(label: "second display", qos: .userInteractive)
    private let out: @Sendable (Unit, Data) -> Void
    private var session: VTCompressionSession?
    private var newest: CVPixelBuffer?
    private var isNew = false, wantsKey = true
    private var inside = 0, frame: Int64 = 0
    private var rate: Double
    private let best: Double
    private var troubleAt = Date.distantPast
    private var pace = DisplayPace()

    init?(width: Int, height: Int, fps: Int, out: @escaping @Sendable (Unit, Data) -> Void) {
        self.out = out
        // About a tenth of a bit per pixel; text stays sharp because still parts cost nothing.
        // Twice the pictures differ half as much, so they need no more in all.
        best = Double(width * height * min(fps, 60)) * 0.1
        rate = best
        super.init()
        // Made for calls: no picture waits for a later one.
        let fast = [kVTVideoEncoderSpecification_EnableLowLatencyRateControl: true] as CFDictionary
        for specification in [fast, nil] where session == nil {
            VTCompressionSessionCreate(allocator: nil, width: Int32(width), height: Int32(height), codecType: kCMVideoCodecType_H264, encoderSpecification: specification, imageBufferAttributes: nil, compressedDataAllocator: nil, outputCallback: nil, refcon: nil, compressionSessionOut: &session)
        }
        guard let session else { return nil }
        for (key, value) in [
            (kVTCompressionPropertyKey_RealTime, true), (kVTCompressionPropertyKey_AllowFrameReordering, false),
            (kVTCompressionPropertyKey_ProfileLevel, kVTProfileLevel_H264_High_AutoLevel),
            (kVTCompressionPropertyKey_ExpectedFrameRate, fps), (kVTCompressionPropertyKey_MaxKeyFrameInterval, 100_000),
            (kVTCompressionPropertyKey_AverageBitRate, Int(rate)),
        ] as [(CFString, Any)] { VTSessionSetProperty(session, key: key, value: value as CFTypeRef) }
        VTCompressionSessionPrepareToEncodeFrames(session)
    }

    func stream(_ s: SCStream, didOutputSampleBuffer b: CMSampleBuffer, of type: SCStreamOutputType) {
        // Without a picture: nothing changed.
        guard type == .screen, let p = CMSampleBufferGetImageBuffer(b) else { return }
        pace.filmed(b, replacing: isNew)
        (newest, isNew) = (p, true)
        encode()
    }

    func stream(_ s: SCStream, didStopWithError e: Error) {
        DispatchQueue.main.async { MainActor.assumeIsolated { Model.shared.second.stop() } }
    }

    private func encode() {
        guard let session, let p = newest, isNew || wantsKey, inside < 2 else { return }
        let key = wantsKey
        (isNew, wantsKey) = (false, false)
        inside += 1
        frame += 1
        let began = DispatchTime.now().uptimeNanoseconds
        let s = VTCompressionSessionEncodeFrame(session, imageBuffer: p, presentationTimeStamp: CMTime(value: Int64(DispatchTime.now().uptimeNanoseconds / 1000), timescale: 1_000_000), duration: .invalid,
                                                frameProperties: key ? [kVTEncodeFrameOptionKey_ForceKeyFrame: true] as CFDictionary : nil, infoFlagsOut: nil) { [weak self] status, _, sample in
            guard let self else { return }
            let unit = status == noErr ? sample.flatMap(Self.unit) : nil
            self.queue.async {
                self.inside -= 1
                self.pace.encoded(since: began, unit: unit, rate: self.rate)
                if let unit { self.out(unit.0, unit.1) } else if key { self.wantsKey = true }
                self.recover()
                self.encode()
            }
        }
        if s != noErr { inside -= 1 }
    }

    /// `linkIsSlow`: the connection fell behind, so smaller pictures from here on.
    func keyWanted(linkIsSlow: Bool) {
        queue.async { [self] in
            if linkIsSlow {
                pace.slow += 1
                rate = max(rate * 0.7, 600_000)
                troubleAt = .now
                setRate()
            }
            wantsKey = true
            encode()
        }
    }

    private func recover() {
        guard rate < best, Date.now.timeIntervalSince(troubleAt) > 3 else { return }
        troubleAt = .now.addingTimeInterval(-2)
        rate = min(best, rate * 1.15)
        setRate()
    }

    private func setRate() {
        if let session { VTSessionSetProperty(session, key: kVTCompressionPropertyKey_AverageBitRate, value: Int(rate) as CFNumber) }
    }

    /// macOS puts a length before each part; the phone's decoder wants marks, and the settings with
    /// every complete picture.
    static func unit(_ s: CMSampleBuffer) -> (Unit, Data)? {
        guard let block = CMSampleBufferGetDataBuffer(s) else { return nil }
        let notes = CMSampleBufferGetSampleAttachmentsArray(s, createIfNecessary: false) as? [[CFString: Any]]
        let isKey = notes?.first?[kCMSampleAttachmentKey_NotSync] as? Bool != true
        let mark: [UInt8] = [0, 0, 0, 1]
        var d = Data(capacity: CMBlockBufferGetDataLength(block) + 128)
        if isKey, let f = CMSampleBufferGetFormatDescription(s) {
            var n = 0
            CMVideoFormatDescriptionGetH264ParameterSetAtIndex(f, parameterSetIndex: 0, parameterSetPointerOut: nil, parameterSetSizeOut: nil, parameterSetCountOut: &n, nalUnitHeaderLengthOut: nil)
            for i in 0..<n {
                var p: UnsafePointer<UInt8>?, size = 0
                guard CMVideoFormatDescriptionGetH264ParameterSetAtIndex(f, parameterSetIndex: i, parameterSetPointerOut: &p, parameterSetSizeOut: &size, parameterSetCountOut: nil, nalUnitHeaderLengthOut: nil) == noErr, let p else { return nil }
                d.append(contentsOf: mark)
                d.append(p, count: size)
            }
        }
        var bytes = [UInt8](repeating: 0, count: CMBlockBufferGetDataLength(block))
        guard CMBlockBufferCopyDataBytes(block, atOffset: 0, dataLength: bytes.count, destination: &bytes) == noErr else { return nil }
        var at = 0
        while at + 4 <= bytes.count {
            let size = Int(bytes[at]) << 24 | Int(bytes[at + 1]) << 16 | Int(bytes[at + 2]) << 8 | Int(bytes[at + 3])
            guard size > 0, at + 4 + size <= bytes.count else { return nil }
            d.append(contentsOf: mark)
            d.append(contentsOf: bytes[(at + 4)..<(at + 4 + size)])
            at += 4 + size
        }
        return (isKey ? .key : .delta, d)
    }

    func stop() {
        queue.async { [self] in
            if let session { VTCompressionSessionInvalidate(session) }
            (session, newest) = (nil, nil)
        }
    }
}

/// Where the time goes, one line a second: `log show --predicate 'category == "display"' --info`.
private struct DisplayPace {
    var slow = 0
    private let log = Logger(subsystem: "app.anyphone.mac", category: "display")
    private var began = DispatchTime.now().uptimeNanoseconds, skipped = 0, keys = 0, bytes = 0
    private var waited: [Double] = [], took: [Double] = []

    mutating func filmed(_ b: CMSampleBuffer, replacing: Bool) {
        if replacing { skipped += 1 }

        waited.append((CMTimeGetSeconds(CMClockGetTime(CMClockGetHostTimeClock())) - CMTimeGetSeconds(CMSampleBufferGetPresentationTimeStamp(b))) * 1000)
    }

    mutating func encoded(since: UInt64, unit: (Unit, Data)?, rate: Double) {
        let now = DispatchTime.now().uptimeNanoseconds
        took.append(Double(now - since) / 1e6)
        bytes += unit?.1.count ?? 0
        if unit?.0 == .key { keys += 1 }
        guard now - began > 1_000_000_000 else { return }
        func of(_ v: [Double]) -> String { v.isEmpty ? "-" : String(format: "%.1f/%.1f", v.sorted()[v.count / 2], v.max() ?? 0) }
        let line = "filmed \(waited.count) sent \(took.count) skipped \(skipped), film \(of(waited)) ms, encode \(of(took)) ms, \(bytes / 1000) kB, keys \(keys), slow \(slow), rate \(Int(rate / 1000))k"
        log.info("\(line, privacy: .public)")
        (began, skipped, keys, bytes, slow, waited, took) = (now, 0, 0, 0, 0, [], [])
    }
}
