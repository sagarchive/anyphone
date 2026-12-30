// mac/Sources/AnyPhone/Live.swift
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
import AppKit
import AVFoundation
import SwiftUI
import CoreMedia
import VideoToolbox

/// Hands live data straight from the engine's thread to whoever shows or plays it.
final class LiveRouter: @unchecked Sendable {
    typealias Taker = @Sendable (Unit, Data) -> Void
    private let lock = NSLock()
    private var takers: [UInt32: Taker] = [:]

    func set(_ stream: UInt32, _ taker: Taker?) { lock.withLock { takers[stream] = taker } }

    func take(stream: UInt32, unit: Unit, data: Data) { lock.withLock { takers[stream] }?(unit, data) }
}

/// Turns the phone's hardware-encoded pictures into what a layer shows, on the Mac's own decoder.
/// Each picture is shown when it is ready: no playback clock, no queue. If the screen is busy, only
/// the newest one counts.
final class Decoder: @unchecked Sendable {
    let layer = CALayer()
    var keyWanted: (@Sendable () -> Void)?
    /// For measuring: called with each finished picture.
    var finished: (@Sendable () -> Void)?
    private var format: CMVideoFormatDescription?
    private var session: VTDecompressionSession?
    private var isHEVC = false, askedForKey = false
    private let lock = NSLock()
    private let screen = NSLock()
    private var newest: CVPixelBuffer?, onScreen: CVPixelBuffer?

    func setCodec(_ c: WireCodec) {
        lock.withLock {
            isHEVC = c == .h265
            format = nil
            endSession()
        }
    }

    /// The encoder separates its parts with 00 00 01 or 00 00 00 01; macOS wants lengths instead.
    static func parts(_ d: Data) -> [Data] {
        var starts: [(mark: Int, body: Int)] = []
        d.withUnsafeBytes { (b: UnsafeRawBufferPointer) in
            var i = 0
            while i + 2 < b.count {
                if b[i + 2] > 1 { i += 3 } else if b[i] == 0 && b[i + 1] == 0 && b[i + 2] == 1 {
                    starts.append((i > 0 && b[i - 1] == 0 ? i - 1 : i, i + 3))
                    i += 3
                } else { i += 1 }
            }
        }
        return starts.indices.map { i in
            let end = i + 1 < starts.count ? starts[i + 1].mark : d.count
            return d[(d.startIndex + starts[i].body)..<(d.startIndex + end)]
        }.filter { !$0.isEmpty }
    }

    func take(_ unit: Unit, _ data: Data) {
        let parts = Self.parts(data)
        lock.lock()
        defer { lock.unlock() }
        let settings = parts.filter(isSetting)
        if !settings.isEmpty, let f = makeFormat(settings), format.map({ !CMFormatDescriptionEqual($0, otherFormatDescription: f) }) ?? true {
            format = f
            if let s = session, !VTDecompressionSessionCanAcceptFormatDescription(s, formatDescription: f) { endSession() }
        }
        let picture = parts.filter { !isSetting($0) }
        guard !picture.isEmpty else { return }
        if unit == .key { askedForKey = false }
        guard let format, let sample = makeSample(picture, format), let session = session ?? makeSession(format) else { return needKey() }
        var flags = VTDecodeInfoFlags()
        let status = VTDecompressionSessionDecodeFrame(session, sampleBuffer: sample, flags: ._EnableAsynchronousDecompression, infoFlagsOut: &flags) { [weak self] status, _, image, _, _ in
            if status == noErr, let image { self?.show(image) } else { self?.lock.withLock { self?.needKey() } }
        }
        if status == kVTInvalidSessionErr { endSession() }
        if status != noErr { needKey() }
    }

    /// Once per gap: asking for every picture that cannot be decoded would only cause more traffic.
    private func needKey() {
        guard !askedForKey else { return }
        askedForKey = true
        keyWanted?()
    }

    private func isSetting(_ p: Data) -> Bool {
        guard let first = p.first else { return false }
        return isHEVC ? (32...34).contains((first >> 1) & 0x3f) : [7, 8].contains(first & 0x1f)
    }

    private func makeFormat(_ sets: [Data]) -> CMVideoFormatDescription? {
        let copies = sets.map { [UInt8]($0) }
        let pointers = copies.map { c -> UnsafeMutablePointer<UInt8> in
            let p = UnsafeMutablePointer<UInt8>.allocate(capacity: c.count)
            p.initialize(from: c, count: c.count)
            return p
        }
        defer { pointers.forEach { $0.deallocate() } }
        let readable = pointers.map { UnsafePointer($0) }, sizes = copies.map(\.count)
        var f: CMFormatDescription?
        if isHEVC {
            CMVideoFormatDescriptionCreateFromHEVCParameterSets(allocator: nil, parameterSetCount: sets.count, parameterSetPointers: readable, parameterSetSizes: sizes, nalUnitHeaderLength: 4, extensions: nil, formatDescriptionOut: &f)
        } else {
            CMVideoFormatDescriptionCreateFromH264ParameterSets(allocator: nil, parameterSetCount: sets.count, parameterSetPointers: readable, parameterSetSizes: sizes, nalUnitHeaderLength: 4, formatDescriptionOut: &f)
        }
        return f
    }

    private func makeSession(_ f: CMVideoFormatDescription) -> VTDecompressionSession? {
        // Memory the screen can read directly, so a picture is never copied by us.
        let wanted: [CFString: Any] = [
            kCVPixelBufferPixelFormatTypeKey: kCVPixelFormatType_32BGRA,
            kCVPixelBufferIOSurfacePropertiesKey: [:] as [String: Any],
            kCVPixelBufferMetalCompatibilityKey: true,
        ]
        var s: VTDecompressionSession?
        guard VTDecompressionSessionCreate(allocator: nil, formatDescription: f, decoderSpecification: nil, imageBufferAttributes: wanted as CFDictionary, outputCallback: nil, decompressionSessionOut: &s) == noErr, let s else { return nil }
        VTSessionSetProperty(s, key: kVTDecompressionPropertyKey_RealTime, value: kCFBooleanTrue)
        session = s
        return s
    }

    private func endSession() {
        if let session { VTDecompressionSessionInvalidate(session) }
        session = nil
    }

    private func makeSample(_ parts: [Data], _ format: CMVideoFormatDescription) -> CMSampleBuffer? {
        let size = parts.reduce(0) { $0 + $1.count + 4 }
        var block: CMBlockBuffer?
        guard CMBlockBufferCreateWithMemoryBlock(allocator: nil, memoryBlock: nil, blockLength: size, blockAllocator: nil, customBlockSource: nil, offsetToData: 0, dataLength: size, flags: kCMBlockBufferAssureMemoryNowFlag, blockBufferOut: &block) == noErr, let block else { return nil }
        var at = 0
        for p in parts {
            withUnsafeBytes(of: UInt32(p.count).bigEndian) { _ = CMBlockBufferReplaceDataBytes(with: $0.baseAddress!, blockBuffer: block, offsetIntoDestination: at, dataLength: 4) }
            p.withUnsafeBytes { _ = CMBlockBufferReplaceDataBytes(with: $0.baseAddress!, blockBuffer: block, offsetIntoDestination: at + 4, dataLength: p.count) }
            at += p.count + 4
        }
        var sample: CMSampleBuffer?, length = size
        guard CMSampleBufferCreateReady(allocator: nil, dataBuffer: block, formatDescription: format, sampleCount: 1, sampleTimingEntryCount: 0, sampleTimingArray: nil, sampleSizeEntryCount: 1, sampleSizeArray: &length, sampleBufferOut: &sample) == noErr else { return nil }
        return sample
    }

    private func show(_ image: CVPixelBuffer) {
        finished?()
        let first = screen.withLock {
            defer { newest = image }
            return newest == nil
        }
        // Already on its way to the screen: the newer picture takes its place.
        guard first else { return }
        DispatchQueue.main.async { [self] in
            guard let image = screen.withLock({ let n = newest; newest = nil; return n }),
                  let surface = CVPixelBufferGetIOSurface(image)?.takeUnretainedValue() else { return }
            CATransaction.begin()
            CATransaction.setDisableActions(true)
            layer.contents = surface
            CATransaction.commit()
            // The decoder reuses its memory once nobody holds it.
            onScreen = image
        }
    }

    /// The picture on screen now.
    @MainActor var current: CVPixelBuffer? { onScreen }

    /// Whether anything has reached the layer.
    @MainActor var hasPicture: Bool { layer.contents != nil }

    @MainActor func clear() {
        lock.withLock {
            endSession()
            format = nil
            askedForKey = false
        }
        layer.contents = nil
        onScreen = nil
    }
}

/// Plays the phone's sound, 48 kHz samples, keeping no more than a few hundredths of a second.
final class Sound: @unchecked Sendable {
    private let engine = AVAudioEngine(), player = AVAudioPlayerNode()
    private let queue = DispatchQueue(label: "sound", qos: .userInteractive)
    private let format = AVAudioFormat(standardFormatWithSampleRate: 48000, channels: 2)!
    private var waiting = 0, running = false

    func play(_ data: Data, channels: Int) {
        queue.async { [self] in
            if !running {
                engine.attach(player)
                engine.connect(player, to: engine.mainMixerNode, format: format)
                guard (try? engine.start()) != nil else { return }
                player.play()
                running = true
            }
            // Falling behind would add delay for good; a dropped hundredth of a second is not heard.
            guard waiting < 6 else { return }
            let frames = data.count / 2 / channels
            guard let b = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(frames)), let out = b.floatChannelData else { return }
            b.frameLength = AVAudioFrameCount(frames)
            data.withUnsafeBytes { raw in
                let s = raw.bindMemory(to: Int16.self)
                for i in 0..<frames {
                    out[0][i] = Float(Int16(littleEndian: s[i * channels])) / 32768
                    out[1][i] = Float(Int16(littleEndian: s[i * channels + channels - 1])) / 32768
                }
            }
            waiting += 1
            player.scheduleBuffer(b) { [self] in queue.async { self.waiting -= 1 } }
        }
    }

    func stop() {
        queue.async { [self] in
            guard running else { return }
            player.stop()
            engine.stop()
            engine.detach(player)
            (running, waiting) = (false, 0)
        }
    }
}

/// A window showing the phone's screen, its camera, or one of its apps.
@MainActor
final class LiveWindow: NSObject, NSWindowDelegate {
    /// In the title bar: that this is the phone right now, and what can be kept of it.
    private struct LiveBar: View {
        let scans: Bool, copy: (Still.Kind) -> Void

        var body: some View {
            HStack(spacing: Space.half) {
                Text("Live").font(.name).foregroundStyle(Ink.signalText).padding(.trailing, Space.half)
                if scans { button("Copy Scan", "doc.viewfinder", "Finds the sheet of paper and puts it on the clipboard, flat and straight") { copy(.scan) } }
                button("Copy Picture", "camera.viewfinder", "Puts this picture on the clipboard, ready to be pasted") { copy(.photo) }
            }
            .padding(.trailing, Space.half)
            .frame(height: 28)
            .fixedSize()
        }

        private func button(_ title: String, _ symbol: String, _ help: String, _ act: @escaping () -> Void) -> some View {
            Button(action: act) { Image(systemName: symbol).font(.symbol(13)).frame(width: 32, height: 24) }
                .buttonStyle(Press(look: .bare, radius: 8)).help(help).accessibilityLabel(title)
        }
    }


    static let firstApp: UInt32 = 16
    let stream: UInt32
    let title: String
    let app: WireApp?
    nonisolated let decoder = Decoder()
    nonisolated let sound = Sound()
    private(set) var window: NSWindow? { didSet { Model.shared.windowChanged(stream, isOpen) } }
    private(set) var info: WireStreamInfo?
    /// Called once the window is closed, by either side.
    var closed: (() -> Void)?
    private var resized: Task<Void, Never>?

    init(stream: UInt32, title: String, app: WireApp? = nil) {
        self.stream = stream
        self.title = title
        self.app = app
        super.init()
        decoder.layer.contentsGravity = .resizeAspect
        decoder.keyWanted = { DispatchQueue.main.async { Model.shared.send(WireKeyframeWanted(stream: stream)) } }
    }

    var isOpen: Bool { window != nil }
    private var scale: CGFloat { window?.backingScaleFactor ?? NSScreen.main?.backingScaleFactor ?? 2 }

    func start() {
        if let window { return window.makeKeyAndOrderFront(nil) }
        let most = UInt32((NSScreen.main?.visibleFrame.height ?? 900) * scale)
        if let app {
            // The shape of a phone, so that apps look the way they were made.
            let height = (NSScreen.main?.visibleFrame.height ?? 900) * 0.8
            open(app, NSSize(width: height * 0.48, height: height))
        } else if stream == 1 {
            Model.shared.send(WireMirrorStart(width: most, height: most, fps: fps, codec: .h264, sound: true, stream: 1))
        } else {
            Model.shared.send(WireCameraStart(front: UserDefaults.standard.bool(forKey: "frontCamera"), width: 1920, height: 1080, fps: 30, codec: .h264))
        }
    }

    /// As smooth as this Mac's screen can show it.
    private var fps: UInt32 { UInt32(min(120, max(60, NSScreen.main?.maximumFramesPerSecond ?? 60))) }

    private func open(_ app: WireApp, _ size: NSSize) {
        // 160 dots per inch is Android's plain size; twice that on a Retina screen.
        Model.shared.send(WireMirrorStart(app: app.id, width: UInt32(size.width * scale), height: UInt32(size.height * scale), dpi: UInt32(160 * scale), fps: fps, codec: .h264, stream: stream))
    }

    /// The phone described the picture: open the window, or fit it to a phone that was turned.
    func show(_ i: WireStreamInfo) {
        let sizeOnly = info != nil && app != nil
        info = i
        decoder.setCodec(i.codec)
        // An app's window was given its size by the user; only the picture inside follows.
        if sizeOnly { return }
        var size = NSSize(width: CGFloat(i.width), height: CGFloat(i.height))
        if i.rotation % 180 != 0 { size = NSSize(width: size.height, height: size.width) }
        let room = NSScreen.main?.visibleFrame.size ?? NSSize(width: 1440, height: 900)
        let f = min(1 / (app == nil ? 1 : scale), room.height * 0.85 / size.height, room.width * 0.85 / size.width)
        let fitted = NSSize(width: size.width * f, height: size.height * f)
        let w = window ?? make()
        if app == nil { w.contentAspectRatio = size } else { w.contentMinSize = NSSize(width: 260, height: 320) }
        w.setContentSize(fitted)
        (w.contentView as? LiveView)?.turn = CGFloat(i.rotation)
        if window == nil {
            window = w
            w.center()
        }
        w.makeKeyAndOrderFront(nil)
        NSApp.activate()
    }

    private func make() -> NSWindow {
        let w = NSWindow(contentRect: .zero, styleMask: [.titled, .closable, .miniaturizable, .resizable], backing: .buffered, defer: false)
        w.title = app?.name ?? Model.shared.phone.map { "\($0.name), \(title.lowercased())" } ?? title
        w.isReleasedWhenClosed = false
        w.delegate = self
        w.backgroundColor = .black
        w.contentView = LiveView(decoder.layer, stream: stream)
        w.makeFirstResponder(w.contentView)
        addButtons(w)
        return w
    }

    private func addButtons(_ w: NSWindow) {
        let row = NSHostingView(rootView: LiveBar(scans: stream == 3) { [weak self] in self?.copy($0) })
        row.setFrameSize(row.fittingSize)
        let bar = NSTitlebarAccessoryViewController()
        bar.layoutAttribute = .trailing
        bar.view = row
        w.addTitlebarAccessoryViewController(bar)
    }

    /// The title says for a moment what happened.
    func copy(_ kind: Still.Kind) {
        guard let p = decoder.current else { return }
        let turn = CGFloat(info?.rotation ?? 0)
        Task {
            let image = await Still.take(p, turn: turn, kind)
            if let image {
                NSPasteboard.general.clearContents()
                NSPasteboard.general.writeObjects([NSImage(cgImage: image, size: .zero)])
            }
            window?.subtitle = image != nil ? "Copied" : "No sheet of paper found"
            try? await Task.sleep(for: .seconds(2))
            window?.subtitle = ""
        }
    }

    /// A phone app gets the new size as a new screen, once the mouse has come to rest.
    func windowDidResize(_ n: Notification) {
        guard let app, info != nil, let size = window?.contentView?.bounds.size else { return }
        resized?.cancel()
        resized = Task {
            try? await Task.sleep(for: .milliseconds(250))
            if !Task.isCancelled, info.map({ abs(CGFloat($0.width) - size.width * scale) > 16 || abs(CGFloat($0.height) - size.height * scale) > 16 }) == true { open(app, size) }
        }
    }

    func windowWillClose(_ n: Notification) {
        Model.shared.send(WireStreamStop(stream: stream))
        end()
    }

    func phoneStopped() {
        window?.delegate = nil
        window?.close()
        end()
    }

    private func end() {
        resized?.cancel()
        window = nil
        info = nil
        decoder.clear()
        sound.stop()
        closed?()
    }
}

/// Shows the pictures, and sends mouse and keyboard back to the phone.
final class LiveView: NSView {
    private let video: CALayer
    private let stream: UInt32
    private var pressed = false
    private var scrolled = NSPoint.zero
    private var lastScroll = Date.distantPast
    var turn: CGFloat = 0 { didSet { needsLayout = true } }

    init(_ video: CALayer, stream: UInt32) {
        self.video = video
        self.stream = stream
        super.init(frame: .zero)
        wantsLayer = true
        layer?.addSublayer(video)
        setAccessibilityLabel(stream == 3 ? "The phone's camera" : "The phone's screen")
        registerForDraggedTypes([.fileURL])
    }

    required init?(coder: NSCoder) { nil }

    override func layout() {
        super.layout()
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        let side = turn.truncatingRemainder(dividingBy: 180) != 0
        video.bounds = side ? CGRect(x: 0, y: 0, width: bounds.height, height: bounds.width) : bounds
        video.position = CGPoint(x: bounds.midX, y: bounds.midY)
        video.setAffineTransform(CGAffineTransform(rotationAngle: -turn * .pi / 180))
        CATransaction.commit()
    }

    /// Everything but the camera can be used with mouse and keyboard.
    private var isUsable: Bool { stream != 3 }
    override var acceptsFirstResponder: Bool { isUsable }
    override func acceptsFirstMouse(for event: NSEvent?) -> Bool { true }

    /// Where the picture is. In full screen it has black on both sides.
    private var area: CGRect {
        guard let i = Model.shared.window(for: stream)?.info, i.width > 0, i.height > 0, bounds.width > 0, bounds.height > 0 else { return bounds }
        let side = i.rotation % 180 != 0, w = CGFloat(i.width), h = CGFloat(i.height)
        return AVMakeRect(aspectRatio: side ? CGSize(width: h, height: w) : CGSize(width: w, height: h), insideRect: bounds)
    }

    /// 0 to 65535 in both directions, from the top left.
    private func spot(_ e: NSEvent) -> (UInt16, UInt16) {
        let p = convert(e.locationInWindow, from: nil), a = area
        let x = min(max((p.x - a.minX) / max(a.width, 1), 0), 1), y = min(max(1 - (p.y - a.minY) / max(a.height, 1), 0), 1)
        return (UInt16(x * 65535), UInt16(y * 65535))
    }

    private func pointer(_ e: NSEvent, _ phase: WirePointerPhase) {
        guard isUsable else { return }
        let (x, y) = spot(e)
        Model.shared.send(WirePointer(stream: stream, phase: phase, x: x, y: y, buttons: 1))
    }

    override func mouseDown(with e: NSEvent) {
        // A point of leeway: the picture is seldom whole points wide.
        pressed = area.insetBy(dx: -1, dy: -1).contains(convert(e.locationInWindow, from: nil))
        if pressed && stream == 1 && isRefused { return explain() }
        if pressed { pointer(e, .down) }
    }
    /// The picture comes, but Android lets nothing be pressed.
    private var isRefused: Bool { Model.shared.beside.screen?.usable == false && Model.shared.extras?.running != true }

    private func explain() {
        pressed = false
        guard let window, window.attachedSheet == nil else { return }
        let a = NSAlert()
        a.messageText = "Allow the mouse and keyboard on your phone"
        a.informativeText = "Android has this switched off, so the phone only shows its screen.\n\n1. On the phone, open AnyPhone and tap Mouse and keyboard, then Allow.\n2. Find AnyPhone. It may be under Installed apps, Downloaded apps or Installed services.\n3. Tap it, turn on the switch, then tap Allow."
        a.beginSheetModal(for: window)
    }

    override func mouseDragged(with e: NSEvent) { if pressed { pointer(e, .move) } }
    override func mouseUp(with e: NSEvent) { if pressed { pointer(e, .up) }; pressed = false }
    override func rightMouseDown(with e: NSEvent) { if isUsable { Keys.press(0xF001, stream: stream) } }

    /// The phone takes whole swipes, so small steps are collected for a moment first.
    override func scrollWheel(with e: NSEvent) {
        guard isUsable, let info = Model.shared.window(for: stream)?.info else { return }
        let f = CGFloat(info.width) / max(area.width, 1) * (e.hasPreciseScrollingDeltas ? 1 : 12)
        scrolled.x += e.scrollingDeltaX * f
        scrolled.y += e.scrollingDeltaY * f
        guard Date.now.timeIntervalSince(lastScroll) > 0.07, abs(scrolled.x) + abs(scrolled.y) > 8 else { return }
        let (x, y) = spot(e)
        Model.shared.send(WireScroll(stream: stream, x: x, y: y, dx: Int32(scrolled.x), dy: Int32(scrolled.y)))
        scrolled = .zero
        lastScroll = .now
    }

    override func keyDown(with e: NSEvent) {
        if let u = Keys.usage(e) { Keys.press(u, stream: stream) } else { interpretKeyEvents([e]) }
    }

    /// After dead keys and input methods, so accents and other scripts work.
    override func insertText(_ s: Any) {
        let text = (s as? NSAttributedString)?.string ?? s as? String ?? ""
        if !text.isEmpty { Model.shared.send(WireTyped(stream: stream, text: text)) }
    }

    override func doCommand(by selector: Selector) {}

    override func performKeyEquivalent(with e: NSEvent) -> Bool {
        guard isUsable, e.modifierFlags.contains(.command) else { return super.performKeyEquivalent(with: e) }
        return Keys.command(e, stream: stream) || super.performKeyEquivalent(with: e)
    }

    override func draggingEntered(_ s: any NSDraggingInfo) -> NSDragOperation { .copy }

    override func performDragOperation(_ s: any NSDraggingInfo) -> Bool {
        let urls = s.draggingPasteboard.readObjects(forClasses: [NSURL.self], options: [.urlReadingFileURLsOnly: true]) as? [URL] ?? []
        Model.shared.sendFiles(urls)
        return !urls.isEmpty
    }
}
