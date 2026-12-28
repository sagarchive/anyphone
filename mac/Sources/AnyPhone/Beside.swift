// mac/Sources/AnyPhone/Beside.swift
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
import AppKit
import Observation
import SwiftUI

/// Pushing the mouse against the side of the screen where the phone lies takes it, and the keyboard,
/// over to the phone. Moving back the same way returns them.
@MainActor @Observable
final class Beside {
    enum Side: String, CaseIterable { case left, right, top, bottom }

    static let stream: UInt32 = 8
    /// How hard to push, in points. Less would take the mouse away from someone aiming at a scroll bar.
    private static let push: CGFloat = 50
    /// The mouse covers the same distance on both screens: a Mac shows about this many points per inch.
    private static let macDensity: CGFloat = 126

    private(set) var isThere = false
    private(set) var isOn = UserDefaults.standard.bool(forKey: "beside")
    var side = Side(rawValue: UserDefaults.standard.string(forKey: "besideSide") ?? "") ?? .right {
        didSet { UserDefaults.standard.set(side.rawValue, forKey: "besideSide") }
    }
    var screen: WireScreen? { didSet { if screen?.usable != true { leave() } else { watch() } } }

    @ObservationIgnored private var tap: CFMachPort?
    @ObservationIgnored private var source: CFRunLoopSource?
    @ObservationIgnored private var pushed: CGFloat = 0
    @ObservationIgnored private var lastPush = Date.distantPast
    @ObservationIgnored private var at = CGPoint.zero
    @ObservationIgnored private var from = CGPoint.zero
    @ObservationIgnored private var isPressed = false
    @ObservationIgnored private var sentAt = Date.distantPast
    @ObservationIgnored private var late: Task<Void, Never>?
    @ObservationIgnored private var scrolled = CGPoint.zero

    // MARK: - On and off

    func set(_ on: Bool) {
        if on, !AXIsProcessTrustedWithOptions([kAXTrustedCheckOptionPrompt.takeUnretainedValue() as String: true] as CFDictionary) {
            Model.shared.problem = "Allow AnyPhone in System Settings, Privacy & Security, Accessibility. Then turn this on again."
            return
        }
        isOn = on
        UserDefaults.standard.set(on, forKey: "beside")
        on ? watch() : stop()
    }

    private func watch() {
        guard isOn, tap == nil, screen?.usable == true, AXIsProcessTrusted() else { return }
        let kinds: [CGEventType] = [.mouseMoved, .leftMouseDown, .leftMouseUp, .leftMouseDragged, .rightMouseDown, .rightMouseUp, .rightMouseDragged, .scrollWheel, .keyDown, .keyUp]
        let mask = kinds.reduce(CGEventMask(0)) { $0 | 1 << $1.rawValue }
        // Runs on the main thread, because its source is added there.
        tap = CGEvent.tapCreate(tap: .cgSessionEventTap, place: .headInsertEventTap, options: .defaultTap, eventsOfInterest: mask, callback: { _, type, event, me in
            guard let me else { return Unmanaged.passUnretained(event) }
            let beside = Unmanaged<Beside>.fromOpaque(me).takeUnretainedValue()
            let mine = MainActor.assumeIsolated { beside.take(type, event) }
            return mine ? nil : Unmanaged.passUnretained(event)
        }, userInfo: Unmanaged.passUnretained(self).toOpaque())
        guard let tap else { return }
        source = CFMachPortCreateRunLoopSource(nil, tap, 0)
        CFRunLoopAddSource(CFRunLoopGetMain(), source, .commonModes)
    }

    func stop() {
        leave()
        if let source { CFRunLoopRemoveSource(CFRunLoopGetMain(), source, .commonModes) }
        if let tap { CFMachPortInvalidate(tap) }
        (tap, source) = (nil, nil)
    }

    // MARK: - Events

    /// Says whether the event belongs to the phone, in which case the Mac never sees it.
    func take(_ type: CGEventType, _ e: CGEvent) -> Bool {
        if type == .tapDisabledByTimeout || type == .tapDisabledByUserInput {
            if let tap { CGEvent.tapEnable(tap: tap, enable: true) }
            return false
        }
        let dx = e.getDoubleValueField(.mouseEventDeltaX), dy = e.getDoubleValueField(.mouseEventDeltaY)
        guard isThere else {
            if type == .mouseMoved { notice(e.location, dx, dy) }
            return false
        }
        switch type {
        case .mouseMoved, .leftMouseDragged, .rightMouseDragged: move(dx, dy)
        case .leftMouseDown: isPressed = true; send(.down)
        case .leftMouseUp: isPressed = false; send(.up)
        case .rightMouseDown: send(.down, button: 2)
        case .scrollWheel: scroll(e)
        case .keyDown: if let n = NSEvent(cgEvent: e) { Keys.send(n, stream: Self.stream) }
        default: break
        }
        return true
    }

    /// Collects pushes against the edge the phone lies at. A second later they no longer count.
    private func notice(_ p: CGPoint, _ dx: CGFloat, _ dy: CGFloat) {
        guard Model.shared.isConnected, NSEvent.pressedMouseButtons == 0, let edge = edge(at: p) else { return pushed = 0 }
        if Date.now.timeIntervalSince(lastPush) > 1 { pushed = 0 }
        lastPush = .now
        let outwards = switch side { case .left: -dx; case .right: dx; case .top: -dy; case .bottom: dy }
        pushed += outwards
        if pushed > Self.push { enter(p, edge) }
    }

    /// The display whose outer edge the mouse is at; none if another display continues there.
    private func edge(at p: CGPoint) -> CGRect? {
        var ids = [CGDirectDisplayID](repeating: 0, count: 16), n: UInt32 = 0
        CGGetActiveDisplayList(16, &ids, &n)
        let all = ids.prefix(Int(n)).map(CGDisplayBounds)
        guard let b = all.first(where: { $0.insetBy(dx: -1, dy: -1).contains(p) }) else { return nil }
        let isAtEdge = switch side {
        case .left: p.x <= b.minX + 1
        case .right: p.x >= b.maxX - 2
        case .top: p.y <= b.minY + 1
        case .bottom: p.y >= b.maxY - 2
        }
        let beyond = switch side {
        case .left: CGPoint(x: b.minX - 4, y: p.y)
        case .right: CGPoint(x: b.maxX + 4, y: p.y)
        case .top: CGPoint(x: p.x, y: b.minY - 4)
        case .bottom: CGPoint(x: p.x, y: b.maxY + 4)
        }
        return isAtEdge && !all.contains { $0.contains(beyond) } ? b : nil
    }

    private var size: CGSize { CGSize(width: CGFloat(max(screen?.width ?? 1, 1)), height: CGFloat(max(screen?.height ?? 1, 1))) }

    private func enter(_ p: CGPoint, _ b: CGRect) {
        guard screen != nil else { return }
        (isThere, from, pushed, scrolled) = (true, p, 0, .zero)
        let across = (p.x - b.minX) / b.width, down = (p.y - b.minY) / b.height
        at = switch side {
        case .left: CGPoint(x: size.width - 1, y: down * size.height)
        case .right: CGPoint(x: 0, y: down * size.height)
        case .top: CGPoint(x: across * size.width, y: size.height - 1)
        case .bottom: CGPoint(x: across * size.width, y: 0)
        }
        CGAssociateMouseAndMouseCursorPosition(0)
        MacPointer.hide()
        send(.hover)
    }

    /// Back to where it left, a step inside.
    func leave() {
        guard isThere else { return }
        if isPressed { send(.up) }
        (isThere, isPressed) = (false, false)
        late?.cancel()
        Model.shared.send(WirePointer(stream: Self.stream, phase: .cancel))
        let step: CGFloat = 6
        let back = switch side {
        case .left: CGPoint(x: from.x + step, y: from.y)
        case .right: CGPoint(x: from.x - step, y: from.y)
        case .top: CGPoint(x: from.x, y: from.y + step)
        case .bottom: CGPoint(x: from.x, y: from.y - step)
        }
        CGWarpMouseCursorPosition(back)
        CGAssociateMouseAndMouseCursorPosition(1)
        MacPointer.show()
    }

    private func move(_ dx: CGFloat, _ dy: CGFloat) {
        let f = max(1, CGFloat(screen?.dpi ?? 420) / Self.macDensity)
        let to = CGPoint(x: at.x + dx * f, y: at.y + dy * f)
        let isBack = switch side {
        case .left: to.x > size.width
        case .right: to.x < 0
        case .top: to.y > size.height
        case .bottom: to.y < 0
        }
        // While something is dragged, the edge holds: nothing can be carried across.
        if isBack && !isPressed { return leave() }
        at = CGPoint(x: min(max(to.x, 0), size.width - 1), y: min(max(to.y, 0), size.height - 1))
        // A mouse may report a thousand times a second; the phone shows at most 120.
        late?.cancel()
        if Date.now.timeIntervalSince(sentAt) >= 0.008 { return send(isPressed ? .move : .hover) }
        late = Task {
            try? await Task.sleep(for: .milliseconds(8))
            if !Task.isCancelled && isThere { send(isPressed ? .move : .hover) }
        }
    }

    private func send(_ phase: WirePointerPhase, button: UInt8 = 1) {
        sentAt = .now
        let (x, y) = spot
        Model.shared.send(WirePointer(stream: Self.stream, phase: phase, x: x, y: y, buttons: button))
    }

    private var spot: (UInt16, UInt16) {
        (UInt16(at.x / max(size.width - 1, 1) * 65535), UInt16(at.y / max(size.height - 1, 1) * 65535))
    }

    private func scroll(_ e: CGEvent) {
        let isSmooth = e.getIntegerValueField(.scrollWheelEventIsContinuous) != 0, f: CGFloat = isSmooth ? 3 : 1
        scrolled.x += e.getDoubleValueField(isSmooth ? .scrollWheelEventPointDeltaAxis2 : .scrollWheelEventFixedPtDeltaAxis2) * f * (isSmooth ? 1 : 100)
        scrolled.y += e.getDoubleValueField(isSmooth ? .scrollWheelEventPointDeltaAxis1 : .scrollWheelEventFixedPtDeltaAxis1) * f * (isSmooth ? 1 : 100)
        guard Date.now.timeIntervalSince(sentAt) > 0.07, abs(scrolled.x) + abs(scrolled.y) > 8 else { return }
        sentAt = .now
        let (x, y) = spot
        Model.shared.send(WireScroll(stream: Self.stream, x: x, y: y, dx: Int32(scrolled.x), dy: Int32(scrolled.y)))
        scrolled = .zero
    }
}

/// macOS hides the pointer only for the app in front. The window server has a switch for that; if a
/// later macOS drops it, the pointer simply stays visible at the edge.
@MainActor
private enum MacPointer {
    private typealias Connection = @convention(c) () -> Int32
    private typealias SetProperty = @convention(c) (Int32, Int32, CFString, CFTypeRef) -> Int32
    private static var isHidden = false

    private static let allow: Void = {
        let all = UnsafeMutableRawPointer(bitPattern: -2)
        guard let c = dlsym(all, "CGSMainConnectionID"), let s = dlsym(all, "CGSSetConnectionProperty") else { return }
        let me = unsafeBitCast(c, to: Connection.self)()
        _ = unsafeBitCast(s, to: SetProperty.self)(me, me, "SetsCursorInBackground" as CFString, kCFBooleanTrue)
    }()

    static func hide() {
        _ = allow
        if !isHidden { CGDisplayHideCursor(CGMainDisplayID()) }
        isHidden = true
    }

    static func show() {
        if isHidden { CGDisplayShowCursor(CGMainDisplayID()) }
        isHidden = false
    }
}

/// Keys as the phone understands them, for live windows and for the phone beside the Mac.
@MainActor
enum Keys {
    /// macOS key codes to USB key numbers, for keys that write nothing.
    private static let plain: [UInt16: UInt16] = [36: 0x28, 76: 0x28, 53: 0x29, 51: 0x2A, 48: 0x2B, 117: 0x4C, 124: 0x4F, 123: 0x50, 125: 0x51, 126: 0x52]
    /// The phone's own shortcuts use Control where a Mac uses Command.
    private static let commands: [String: UInt16] = ["c": 0x06, "x": 0x1B, "a": 0x04, "z": 0x1D]

    static func press(_ usage: UInt16, control: Bool = false, stream: UInt32) {
        Model.shared.send(WireKey(stream: stream, usage: usage, modifiers: control ? 1 : 0, down: true))
    }

    static func usage(_ e: NSEvent) -> UInt16? { plain[e.keyCode] }

    /// Command with a letter; says whether the phone knows it.
    static func command(_ e: NSEvent, stream: UInt32) -> Bool {
        let letter = e.charactersIgnoringModifiers ?? ""
        if let u = commands[letter] {
            press(u, control: true, stream: stream)
        } else if letter == "v" {
            if let t = NSPasteboard.general.string(forType: .string) { Model.shared.send(WireTyped(stream: stream, text: t)) }
        } else if let u: UInt16 = ["1": 0xF002, "2": 0xF003, "3": 0xF004][letter] {
            press(u, stream: stream)
        } else {
            return false
        }
        return true
    }

    /// Without a text field of ours in between, so without input methods.
    static func send(_ e: NSEvent, stream: UInt32) {
        if e.modifierFlags.contains(.command) {
            _ = command(e, stream: stream)
        } else if let u = plain[e.keyCode] {
            press(u, stream: stream)
        } else if let t = e.characters, !t.isEmpty, t.unicodeScalars.allSatisfy({ $0.value >= 0x20 && !(0xF700...0xF8FF).contains($0.value) }) {
            Model.shared.send(WireTyped(stream: stream, text: t))
        }
    }
}

/// Where the phone lies: it is dragged to a side of the Mac.
struct BesideView: View {
    private let beside = Model.shared.beside
    @State private var drag = CGSize.zero
    @Environment(\.accessibilityReduceMotion) private var still
    private let mac = CGSize(width: 176, height: 116), phone = CGSize(width: 44, height: 88)

    private func home(_ s: Beside.Side) -> CGSize {
        let x = (mac.width + phone.width) / 2 + 12, y = (mac.height + phone.height) / 2 + 12
        return switch s { case .left: CGSize(width: -x, height: 0); case .right: CGSize(width: x, height: 0); case .top: CGSize(width: 0, height: -y); case .bottom: CGSize(width: 0, height: y) }
    }

    var body: some View {
        VStack(spacing: Space.edge) {
            ZStack {
                laptop
                RoundedRectangle(cornerRadius: 8, style: .continuous).fill(Ink.ink)
                    .frame(width: phone.width, height: phone.height)
                    .overlay { Image(systemName: "arrow.up.and.down.and.arrow.left.and.right").font(.symbol(14)).foregroundStyle(Ink.onInk) }
                    .contentShape(.rect)
                    .accessibilityHidden(true)
                    .offset(x: home(beside.side).width + drag.width, y: home(beside.side).height + drag.height)
                    .gesture(DragGesture(minimumDistance: 0)
                        // One to one with the hand, from where it was taken.
                        .onChanged { drag = $0.translation }
                        .onEnded(drop))
            }
            .frame(maxWidth: .infinity, minHeight: 344)
            .background(Ink.module, in: .rect(cornerRadius: 16, style: .continuous))
            Choice(title: "The phone lies", all: [("Left", Beside.Side.left), ("Right", .right), ("Above", .top), ("Below", .bottom)],
                   value: Binding(get: { beside.side }, set: { s in withAnimation(still ? nil : Motion.touch) { beside.side = s } }))
            Toggle("Move this Mac's mouse and keyboard to the phone", isOn: Binding(get: { beside.isOn }, set: { beside.set($0) })).toggleStyle(Switch())
            Text(beside.isOn && beside.screen?.usable != true ? "On the phone, turn on Mouse and keyboard in AnyPhone."
                 : "Push the pointer against that side of the screen to reach the phone. Move it back to return.")
                .font(.label).foregroundStyle(Ink.soft).frame(maxWidth: .infinity, alignment: .leading).fixedSize(horizontal: false, vertical: true)
        }
        .padding(Space.page)
        .frame(width: 400)
        .paper()
    }

    /// This Mac: a screen and what it stands on.
    private var laptop: some View {
        VStack(spacing: 0) {
            RoundedRectangle(cornerRadius: 8, style: .continuous).strokeBorder(Ink.ink, lineWidth: 2)
                .frame(width: 152, height: 104)
                .overlay { Text("This Mac").font(.label).foregroundStyle(Ink.soft) }
            RoundedRectangle(cornerRadius: 4, style: .continuous).fill(Ink.ink).frame(width: mac.width, height: 8).padding(.top, 4)
        }
        .accessibilityHidden(true)
    }

    /// Lands on the side it was thrown towards, not the one it was let go over.
    private func drop(_ g: DragGesture.Value) {
        let end = CGSize(width: home(beside.side).width + g.predictedEndTranslation.width, height: home(beside.side).height + g.predictedEndTranslation.height)
        let near = Beside.Side.allCases.min { distance(home($0), end) < distance(home($1), end) } ?? beside.side
        // The outline stays where the hand left it, and moves on from there.
        let before = home(beside.side), after = home(near)
        drag = CGSize(width: before.width + g.translation.width - after.width, height: before.height + g.translation.height - after.height)
        beside.side = near
        withAnimation(still ? nil : Motion.thrown) { drag = .zero }
    }

    private func distance(_ a: CGSize, _ b: CGSize) -> CGFloat { hypot(a.width - b.width, a.height - b.height) }
}
