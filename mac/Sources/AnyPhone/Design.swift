// mac/Sources/AnyPhone/Design.swift
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
import AppKit
import SwiftUI

/// The colours of DESIGN.md: ink on surface, and one signal for what is live, wrong or final.
enum Ink {
    static let surface = pair(0xF3F0E9, 0x000000)
    static let module = pair(0xFCFAF6, 0x151514)
    static let inset = pair(0xE6E2D8, 0x262523)
    static let ink = pair(0x12110F, 0xF5F3EE)
    static let onInk = pair(0xF3F0E9, 0x000000)
    static let soft = pair(0x5C5850, 0xA8A49B, strong: (0x12110F, 0xF5F3EE))
    static let line = pair(0xD5D0C4, 0x2B2A28, strong: (0x7E796E, 0x7C786F))
    static let edge = pair(0x7E796E, 0x7C786F, strong: (0x12110F, 0xF5F3EE))
    static let signalText = pair(0xB8141A, 0xFF6B63)
    static let signal = Color(nsColor: rgb(0xC8181E))

    private static func rgb(_ v: UInt32) -> NSColor {
        NSColor(srgbRed: CGFloat(v >> 16 & 0xFF) / 255, green: CGFloat(v >> 8 & 0xFF) / 255, blue: CGFloat(v & 0xFF) / 255, alpha: 1)
    }

    /// `strong`: for people who asked macOS for more contrast.
    private static func pair(_ light: UInt32, _ dark: UInt32, strong: (UInt32, UInt32)? = nil) -> Color {
        Color(nsColor: NSColor(name: nil) { look in
            let isDark = look.bestMatch(from: [.aqua, .darkAqua]) == .darkAqua
            if let strong, NSWorkspace.shared.accessibilityDisplayShouldIncreaseContrast { return rgb(isDark ? strong.1 : strong.0) }
            return rgb(isDark ? dark : light)
        })
    }
}

/// Three layers: names in bold, words in regular, times and amounts in fixed width.
extension Font {
    static let display = Font.custom("SpaceGrotesk-Bold", fixedSize: 20)
    static let name = Font.custom("SpaceGrotesk-Bold", fixedSize: 13)
    static let words = Font.custom("SpaceGrotesk-Regular", fixedSize: 13)
    static let label = Font.custom("SpaceGrotesk-Regular", fixedSize: 12)
    static let hint = Font.custom("SpaceGrotesk-Regular", fixedSize: 11)
    static let meta = Font.custom("SpaceMono-Regular", fixedSize: 12)
    static func symbol(_ size: CGFloat = 14) -> Font { .system(size: size, weight: .medium) }
}

enum Fonts {
    /// Info.plist names the folder; this is for copies started without one, and says if they are missing.
    @discardableResult static func load() -> Bool {
        let all = ["SpaceGrotesk-Bold", "SpaceGrotesk-Regular", "SpaceMono-Regular"]
        for n in all where NSFont(name: n, size: 12) == nil {
            if let u = Bundle.main.url(forResource: n, withExtension: "ttf", subdirectory: "Fonts") { CTFontManagerRegisterFontsForURL(u as CFURL, .process, nil) }
        }
        return all.allSatisfy { NSFont(name: $0, size: 12)?.fontName == $0 }
    }
}

/// What people touch moves on springs that can be turned round at any moment; what the app shows by
/// itself comes quickly and settles.
enum Motion {
    static let touch = Animation.spring(response: 0.3, dampingFraction: 1)
    static let thrown = Animation.spring(response: 0.3, dampingFraction: 0.8)
    static let press = Animation.easeOut(duration: 0.1)
    static let enter = Animation.timingCurve(0.23, 1, 0.32, 1, duration: 0.2)
}

enum Space {
    static let half: CGFloat = 4, gap: CGFloat = 8, inside: CGFloat = 12, edge: CGFloat = 16, page: CGFloat = 24, cell: CGFloat = 72
}

extension View {
    /// Every window and page starts from this.
    func paper() -> some View { font(.words).symbolRenderingMode(.monochrome).foregroundStyle(Ink.ink).tint(Ink.ink).background(Ink.surface) }

    /// For a block that is one stop for the keyboard and marks its own place: what lies inside it is
    /// not marked as well.
    func marksItself() -> some View { environment(\.isInBlock, true) }

    /// Two points wide, two points outside. Only for the keyboard.
    func ring(_ on: Bool, radius: CGFloat) -> some View { modifier(Ring(isOn: on, radius: radius)) }
}

private struct Ring: ViewModifier {
    let isOn: Bool, radius: CGFloat

    func body(content: Content) -> some View {
        content.overlay {
            if isOn && KeyUse.shared.isOn { RoundedRectangle(cornerRadius: radius + 3, style: .continuous).inset(by: -4).strokeBorder(Ink.ink, lineWidth: 2) }
        }
    }
}

/// Whether someone is finding their way with the keyboard: from the first Tab or arrow key to the
/// next click. macOS puts the focus somewhere in every new window; a mouse has no use for seeing it.
@MainActor @Observable
final class KeyUse {
    static let shared = KeyUse()
    private(set) var isOn = false
    @ObservationIgnored private var monitor: Any?

    func start() {
        guard monitor == nil else { return }
        monitor = NSEvent.addLocalMonitorForEvents(matching: [.keyDown, .leftMouseDown, .rightMouseDown]) { e in
            // Tab and the four arrows.
            let now: Bool? = e.type != .keyDown ? false : [48, 123, 124, 125, 126].contains(e.keyCode) ? true : nil
            MainActor.assumeIsolated { if let now, now != KeyUse.shared.isOn { KeyUse.shared.isOn = now } }
            return e
        }
    }
}

private struct InBlock: EnvironmentKey { static let defaultValue = false }
private struct PageEdge: EnvironmentKey { static let defaultValue = Space.page }
extension EnvironmentValues {
    var isInBlock: Bool { get { self[InBlock.self] } set { self[InBlock.self] = newValue } }
    /// Where everything on a page begins and ends: its name, its rows, its tiles.
    var pageEdge: CGFloat { get { self[PageEdge.self] } set { self[PageEdge.self] = newValue } }
}

// MARK: - Buttons

/// The five states every button has: default, under the pointer, pressed, disabled, keyboard focus.
struct Press: ButtonStyle {
    enum Look { case solid, quiet, bare, critical }
    var look = Look.quiet
    var radius: CGFloat = 16
    /// A button with words; otherwise the label brings its own size.
    var isPill = false

    func makeBody(configuration c: Configuration) -> some View { Face(c: c, style: self) }

    private struct Face: View {
        let c: Configuration, style: Press
        @Environment(\.isEnabled) private var isEnabled
        @Environment(\.isFocused) private var isFocused
        @Environment(\.isInBlock) private var isInBlock
        @Environment(\.accessibilityReduceMotion) private var still
        @State private var isUnderPointer = false

        private var fill: Color {
            // Grey, and still to be read: what cannot be pressed now is part of the page too.
            if !isEnabled { return style.look == .bare ? .clear : Ink.inset }
            let on = isUnderPointer || c.isPressed
            return switch style.look {
            case .solid: Ink.ink.opacity(on ? 0.85 : 1)
            case .quiet: on ? Ink.line : Ink.inset
            case .bare: on ? Ink.inset : .clear
            case .critical: Ink.signal.opacity(on ? 0.85 : 1)
            }
        }

        var body: some View {
            c.label
                .padding(.horizontal, style.isPill ? Space.edge : 0)
                .frame(minHeight: style.isPill ? 32 : nil)
                .font(style.isPill ? .name : nil)
                .foregroundStyle(!isEnabled ? Ink.soft : style.look == .solid ? Ink.onInk : style.look == .critical ? .white : Ink.ink)
                .background(fill, in: .rect(cornerRadius: style.radius, style: .continuous))
                .contentShape(.rect(cornerRadius: style.radius, style: .continuous))
                .ring(isFocused && !isInBlock, radius: style.radius)
                .scaleEffect(c.isPressed && !still ? 0.97 : 1)
                .animation(c.isPressed ? Motion.press : Motion.touch, value: c.isPressed)
                .opacity(isEnabled ? 1 : 0.6)
                .onHover { isUnderPointer = $0 && isEnabled }
                .focusEffectDisabled()
        }
    }
}

/// Draws nothing of its own; for a picture that can be pressed.
struct Bare: ButtonStyle {
    func makeBody(configuration c: Configuration) -> some View { Inner(c: c) }

    private struct Inner: View {
        let c: Configuration
        @Environment(\.isFocused) private var isFocused
        @Environment(\.accessibilityReduceMotion) private var still

        var body: some View {
            c.label.scaleEffect(c.isPressed && !still ? 0.97 : 1).opacity(c.isPressed ? 0.7 : 1)
                .animation(c.isPressed ? Motion.press : Motion.touch, value: c.isPressed)
                .ring(isFocused, radius: 8).focusEffectDisabled()
        }
    }
}

extension ButtonStyle where Self == Press {
    static var solid: Press { Press(look: .solid, radius: Space.gap, isPill: true) }
    static var quiet: Press { Press(look: .quiet, radius: Space.gap, isPill: true) }
    static var critical: Press { Press(look: .critical, radius: Space.gap, isPill: true) }
}

/// A symbol with a name for VoiceOver and the pointer, 32 by 32.
struct SymbolButton: View {
    let title: String, symbol: String, look: Press.Look, action: () -> Void

    init(_ title: String, _ symbol: String, _ look: Press.Look = .bare, action: @escaping () -> Void) {
        (self.title, self.symbol, self.look, self.action) = (title, symbol, look, action)
    }

    var body: some View {
        Button(action: action) { Image(systemName: symbol).font(.symbol()).frame(width: 32, height: 32) }
            .buttonStyle(Press(look: look, radius: Space.gap))
            .help(title)
            .accessibilityLabel(title)
    }
}

/// On: the knob lies right in ink. Off: an outline that can be found without reading.
struct Switch: ToggleStyle {
    func makeBody(configuration c: Configuration) -> some View {
        Button { c.isOn.toggle() } label: {
            HStack(spacing: Space.edge) {
                c.label.frame(maxWidth: .infinity, alignment: .leading).multilineTextAlignment(.leading)
                Capsule().fill(c.isOn ? Ink.ink : .clear)
                    .overlay { Capsule().strokeBorder(c.isOn ? .clear : Ink.edge, lineWidth: 1.5) }
                    .overlay(alignment: c.isOn ? .trailing : .leading) { Circle().fill(c.isOn ? Ink.onInk : Ink.edge).padding(4) }
                    .frame(width: 36, height: 20)
                    .animation(Motion.touch, value: c.isOn)
            }
            .frame(minHeight: 32)
            .contentShape(.rect)
        }
        .buttonStyle(Press(look: .bare, radius: 8))
        .accessibilityRepresentation { Toggle(isOn: c.$isOn) { c.label } }
    }
}

/// A few answers, one of them chosen.
struct Choice<T: Hashable>: View {
    let title: String, all: [(String, T)]
    @Binding var value: T

    var body: some View {
        HStack(spacing: 4) {
            ForEach(all, id: \.1) { name, v in
                Button { value = v } label: { Text(name).font(.label).lineLimit(1).frame(maxWidth: .infinity, minHeight: 28) }
                    .buttonStyle(Press(look: value == v ? .solid : .bare, radius: 12))
                    .accessibilityAddTraits(value == v ? .isSelected : [])
            }
        }
        .padding(4)
        .background(Ink.inset, in: .rect(cornerRadius: 16, style: .continuous))
        .accessibilityElement(children: .contain)
        .accessibilityLabel(title)
    }
}

/// A field to write in: an edge that can be found, a ring once it is being written in.
struct Field: View {
    let prompt: String, symbol: String?
    @Binding var text: String
    var lines = 1
    var submit: () -> Void = {}
    @FocusState private var isFocused: Bool

    init(_ prompt: String, text: Binding<String>, symbol: String? = nil, lines: Int = 1, submit: @escaping () -> Void = {}) {
        (self.prompt, _text, self.symbol, self.lines, self.submit) = (prompt, text, symbol, lines, submit)
    }

    var body: some View {
        HStack(spacing: Space.gap) {
            if let symbol { Image(systemName: symbol).font(.symbol(12)).foregroundStyle(Ink.soft).accessibilityHidden(true) }
            TextField(prompt, text: $text, prompt: Text(verbatim: ""), axis: lines > 1 ? .vertical : .horizontal)
                .textFieldStyle(.plain)
                // macOS draws its own prompt too faintly to be read.
                .background(alignment: .leading) { if text.isEmpty { Text(prompt).foregroundStyle(Ink.soft).lineLimit(1).accessibilityHidden(true) } }
                .lineLimit(1...lines)
                .focused($isFocused)
                .onSubmit(submit)
            if symbol != nil && !text.isEmpty {
                Button { text = "" } label: { Image(systemName: "xmark").font(.symbol(10)).frame(width: 24, height: 24) }
                    .buttonStyle(Press(look: .bare, radius: 12)).accessibilityLabel("Clear")
            }
        }
        .padding(.leading, Space.inside)
        .padding(.trailing, symbol != nil && !text.isEmpty ? 4 : Space.inside)
        .padding(.vertical, 8)
        .frame(minHeight: 32)
        .background(Ink.module, in: .rect(cornerRadius: 16, style: .continuous))
        .overlay { RoundedRectangle(cornerRadius: 16, style: .continuous).strokeBorder(isFocused ? Ink.ink : Ink.edge, lineWidth: isFocused ? 2 : 1) }
        .contentShape(.rect)
        .onTapGesture { isFocused = true }
    }
}

struct Hairline: View {
    var body: some View { Rectangle().fill(Ink.line).frame(height: 1).accessibilityHidden(true) }
}

// MARK: - Amounts

/// A number read across a table: battery, call time, pairing number, one-time code.
struct Readout: View {
    let text: String, size: CGFloat
    var color = Ink.ink

    var body: some View {
        Text(text)
            .font(.custom("SpaceGrotesk-Bold", fixedSize: size))
            .monospacedDigit()
            .foregroundStyle(color)
            .lineLimit(1)
            .minimumScaleFactor(0.5)
    }
}

/// How much of something: ten blocks, filled up to the value.
struct Segments: View {
    /// 0 to 1
    let value: Double
    var color = Ink.ink
    var height: CGFloat = 8

    var body: some View {
        Canvas { g, size in
            let n = 10, gap: CGFloat = 2, w = (size.width - gap * CGFloat(n - 1)) / CGFloat(n), full = min(max(value, 0), 1) * Double(n)
            for i in 0..<n {
                let r = CGRect(x: CGFloat(i) * (w + gap), y: 0, width: w, height: size.height), block = Path(roundedRect: r, cornerRadius: 2)
                g.fill(block, with: .color(color.opacity(0.16)))
                let part = min(max(full - Double(i), 0), 1)
                guard part > 0 else { continue }
                g.drawLayer { l in
                    l.clip(to: Path(CGRect(x: r.minX, y: 0, width: w * part, height: size.height)))
                    l.fill(block, with: .color(color))
                }
            }
        }
        .frame(height: height)
        .accessibilityHidden(true)
    }
}

/// The same blocks with a handle: for the pointer, the arrow keys, or VoiceOver.
struct SegmentSlider: View {
    let title: String
    /// 0 to 100
    let value: Double
    let set: (Double) -> Void
    /// Only while it is held; otherwise the phone's own value counts.
    @State private var held: Double?
    @FocusState private var isFocused: Bool

    var body: some View {
        GeometryReader { g in
            let v = min(max((held ?? value) / 100, 0), 1)
            Segments(value: v)
                .frame(maxHeight: .infinity)
                .overlay(alignment: .leading) {
                    RoundedRectangle(cornerRadius: 3, style: .continuous).fill(Ink.ink)
                        .overlay { RoundedRectangle(cornerRadius: 5, style: .continuous).inset(by: -2).strokeBorder(Ink.module, lineWidth: 2) }
                        .frame(width: 6, height: 20)
                        .offset(x: (g.size.width - 6) * v)
                }
                .contentShape(.rect)
                .gesture(DragGesture(minimumDistance: 0)
                    .onChanged { held = Double(min(max($0.location.x / max(g.size.width, 1), 0), 1)) * 100 }
                    .onEnded { _ in if let h = held { set(h) } })
        }
        .frame(height: 32)
        .onChange(of: value) { held = nil }
        .focusable(interactions: .edit)
        .focused($isFocused)
        .focusEffectDisabled()
        .ring(isFocused, radius: 4)
        .onMoveCommand { d in
            if d == .right || d == .up { step(5) }
            if d == .left || d == .down { step(-5) }
        }
        .accessibilityElement()
        .accessibilityLabel(title)
        .accessibilityValue("\(Int(held ?? value)) percent")
        .accessibilityAdjustableAction { step($0 == .increment ? 5 : -5) }
        .help(title)
    }

    private func step(_ by: Double) {
        let v = min(max((held ?? value) + by, 0), 100)
        held = v
        set(v)
    }
}

// MARK: - Rows

/// The one row there is, on every page: a picture, one column of words, the time at its right end,
/// and what can be done. All that is read begins on the same line, all times end on the same line.
struct Line<Picture: View, More: View, End: View>: View {
    let title: String, time: String?
    var isOn = false
    var align = VerticalAlignment.center
    @ViewBuilder let picture: Picture
    /// Below the title.
    @ViewBuilder let more: More
    @ViewBuilder let end: End

    init(_ title: String, _ time: String? = nil, isOn: Bool = false, align: VerticalAlignment = .center, @ViewBuilder picture: () -> Picture, @ViewBuilder more: () -> More, @ViewBuilder end: () -> End = { EmptyView() }) {
        (self.title, self.time, self.isOn, self.align) = (title, time, isOn, align)
        (self.picture, self.more, self.end) = (picture(), more(), end())
    }

    var body: some View {
        HStack(alignment: align, spacing: Space.inside) {
            picture.frame(width: 36, height: 36)
            VStack(alignment: .leading, spacing: 2) {
                HStack(alignment: .firstTextBaseline, spacing: Space.gap) {
                    Text(title).font(.name).lineLimit(1)
                    Spacer(minLength: 0)
                    if let time { Text(time).font(.meta).foregroundStyle(isOn ? Ink.onInk : Ink.soft).lineLimit(1).fixedSize() }
                }
                more.foregroundStyle(isOn ? Ink.onInk : Ink.soft)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            end
        }
    }
}

/// A symbol where other rows have a picture.
struct Sign: View {
    let symbol: String
    init(_ symbol: String) { self.symbol = symbol }

    var body: some View {
        Image(systemName: symbol).font(.symbol(16)).frame(width: 36, height: 36).background(Ink.inset, in: .rect(cornerRadius: 8, style: .continuous)).accessibilityHidden(true)
    }
}

extension View {
    /// A bare symbol is 32 wide to be hit, but drawn in the middle of that. This lets what is seen,
    /// not what is hit, end on the margin.
    func flush(_ edge: Edge.Set = .trailing) -> some View { padding(edge, -Space.gap) }
}

// MARK: - Pages

/// Name on the left, what can be done on the right, a hairline below. The same 56 points on every page.
struct PageHeader<Actions: View>: View {
    let title: String, count: Int?
    @ViewBuilder let actions: Actions
    @Environment(\.pageEdge) private var edge

    init(_ title: String, count: Int? = nil, @ViewBuilder actions: () -> Actions = { EmptyView() }) {
        (self.title, self.count, self.actions) = (title, count, actions())
    }

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: Space.gap) {
                Text(title).font(.display).lineLimit(1).accessibilityAddTraits(.isHeader)
                if let count, count > 0 { Text("\(count)").font(.meta).foregroundStyle(Ink.soft) }
                Spacer(minLength: Space.gap)
                actions
            }
            .padding(.horizontal, edge)
            .frame(height: 55)
            Hairline()
        }
    }
}

/// Symbol, name, explanation and the way on, one below the other in the middle of the space there is.
struct Blank<Action: View>: View {
    let title: String, symbol: String, text: String?
    @ViewBuilder let action: Action

    init(_ title: String, _ symbol: String, _ text: String? = nil, @ViewBuilder action: () -> Action = { EmptyView() }) {
        (self.title, self.symbol, self.text, self.action) = (title, symbol, text, action())
    }

    var body: some View {
        VStack(spacing: Space.gap) {
            Image(systemName: symbol).font(.system(size: 40, weight: .regular)).foregroundStyle(Ink.soft).frame(height: 48).padding(.bottom, Space.gap).accessibilityHidden(true)
            Text(title).font(.display).multilineTextAlignment(.center).fixedSize(horizontal: false, vertical: true)
            if let text { Text(text).foregroundStyle(Ink.soft).multilineTextAlignment(.center).frame(maxWidth: 360).fixedSize(horizontal: false, vertical: true) }
            action.padding(.top, Space.gap)
        }
        .padding(Space.page)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }
}

/// The name of a group, nearer to what it names than to what is above.
struct Heading: View {
    let text: String
    init(_ text: String) { self.text = text }

    var body: some View {
        Text(text).font(.name).lineLimit(1).frame(maxWidth: .infinity, alignment: .leading).frame(height: 16).accessibilityAddTraits(.isHeader)
    }
}
