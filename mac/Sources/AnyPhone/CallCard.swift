// mac/Sources/AnyPhone/CallCard.swift
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
import AppKit
import AVFoundation
import SwiftUI

/// A call lives where the eye already goes for it: it grows out of the notch, and draws back beside it
/// once you talk. On a Mac without a notch it hangs below the menu bar.
@MainActor
final class CallCard {
    static let shared = CallCard()
    private var panel: Hanging?
    private var isTalking = false, isUnderPointer = false

    /// The menu bar's strip is not for windows, unless they say so themselves.
    class Hanging: NSPanel {
        override func constrainFrameRect(_ r: NSRect, to screen: NSScreen?) -> NSRect { r }
    }

    /// How a call is laid out on one screen.
    struct Place: Equatable {
        /// Zero without a notch.
        var notch = CGSize.zero
        static let width: CGFloat = 500, row: CGFloat = 56
        var bar: CGFloat { notch.height > 0 ? notch.height : 40 }
        func height(isOpen: Bool) -> CGFloat { isOpen ? (notch.height > 0 ? notch.height : 0) + Self.row : bar }
    }

    static var screen: NSScreen? { NSScreen.main ?? NSScreen.screens.first }

    static var place: Place {
        guard let s = screen, s.safeAreaInsets.top > 0, let l = s.auxiliaryTopLeftArea, let r = s.auxiliaryTopRightArea else { return Place() }
        return Place(notch: CGSize(width: r.minX - l.maxX, height: s.safeAreaInsets.top))
    }

    func show(_ call: WireCall?) {
        guard let call else { return leave() }
        NoteCard.shared.leave()
        if panel == nil {
            // Does not take the keyboard away from what you are typing.
            let p = Hanging(contentRect: frame(isOpen: false), styleMask: [.nonactivatingPanel, .borderless], backing: .buffered, defer: false)
            p.title = "Call"
            p.level = .statusBar
            p.collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary, .stationary]
            p.isReleasedWhenClosed = false
            p.isOpaque = false
            p.backgroundColor = .clear
            p.hasShadow = false
            // It continues the notch, which is black in light mode, too.
            p.appearance = NSAppearance(named: .darkAqua)
            let v = NSHostingView(rootView: CallView(place: Self.place))
            v.sizingOptions = []
            p.contentView = v
            panel = p
        }
        isTalking = call.state == .active
        panel?.orderFrontRegardless()
        fit()
    }

    private func frame(isOpen: Bool) -> NSRect {
        let place = Self.place, h = place.height(isOpen: isOpen)
        guard let s = Self.screen else { return NSRect(x: 0, y: 0, width: Place.width, height: h) }
        let top = place.notch.height > 0 ? s.frame.maxY : s.visibleFrame.maxY - 8
        return NSRect(x: s.frame.midX - Place.width / 2, y: top - h, width: Place.width, height: h)
    }

    func pointer(isOver: Bool) {
        isUnderPointer = isOver
        fit()
    }

    /// The whole strip, or only what fits beside the notch. The phone says something new every now and
    /// then, which must not close it under the pointer.
    private func fit() {
        guard let p = panel else { return }
        let end = frame(isOpen: !isTalking || isUnderPointer)
        guard p.frame != end else { return }
        if NSWorkspace.shared.accessibilityDisplayShouldReduceMotion { return p.setFrame(end, display: true) }
        NSAnimationContext.runAnimationGroup { c in
            c.duration = 0.2
            c.timingFunction = CAMediaTimingFunction(controlPoints: 0.23, 1, 0.32, 1)
            p.animator().setFrame(end, display: true)
        }
    }

    private func leave() {
        guard let p = panel else { return }
        // A new call in the meantime gets a card of its own.
        panel = nil
        isUnderPointer = false
        NSAnimationContext.runAnimationGroup({ c in
            c.duration = 0.12
            c.timingFunction = CAMediaTimingFunction(name: .easeOut)
            p.animator().alphaValue = 0
        }, completionHandler: { MainActor.assumeIsolated { p.close() } })
    }
}

struct CallView: View {
    let place: CallCard.Place
    private let model = Model.shared
    /// So that the card does not go blank while it fades.
    @State private var last: WireCall?
    @State private var isUnderPointer: Bool

    init(place: CallCard.Place, isUnderPointer: Bool = false) {
        self.place = place
        _isUnderPointer = State(initialValue: isUnderPointer)
    }

    var body: some View {
        Group {
            if let c = model.call ?? last { card(c) }
        }
        .onChange(of: model.call, initial: true) { _, c in if let c { last = c } }
    }

    /// While talking there is only the time and what ends the call; under the pointer all of it.
    private func card(_ c: WireCall) -> some View {
        let isOpen = c.state != .active || isUnderPointer, hasNotch = place.notch.height > 0
        return VStack(spacing: 0) {
            if hasNotch || !isOpen { bar(c, isOpen: isOpen) }
            if isOpen { row(c) }
            Spacer(minLength: 0)
        }
        // Never taller than the window: what does not fit yet is cut off below, not pushed out above.
        .frame(minWidth: 0, maxWidth: .infinity, minHeight: 0, maxHeight: .infinity, alignment: .top)
        .clipped()
        .font(.words)
        .symbolRenderingMode(.monochrome)
        .foregroundStyle(Ink.ink)
        .background(.black, in: UnevenRoundedRectangle(topLeadingRadius: hasNotch ? 0 : 16, bottomLeadingRadius: 16, bottomTrailingRadius: 16, topTrailingRadius: hasNotch ? 0 : 16, style: .continuous))
        .onHover { over in
            isUnderPointer = over
            CallCard.shared.pointer(isOver: over)
        }
    }

    /// Left and right of the notch.
    private func bar(_ c: WireCall, isOpen: Bool) -> some View {
        HStack(spacing: 0) {
            HStack(spacing: Space.gap) {
                if let app = c.app { AppIcon(app: app, size: 18) } else { Image(systemName: c.state == .ringing ? "phone.arrow.down.left.fill" : "phone.fill").font(.symbol(12)) }
                if c.state == .active, c.sinceMs > 0 { time(c) } else if c.state == .active { Text("On a call").font(.name) } else { Text(c.state == .ringing ? "Incoming" : "Calling").font(.name) }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            Color.clear.frame(width: place.notch.width)
            HStack(spacing: Space.half) {
                if !isOpen { ForEach(answers(c).suffix(2), id: \.name) { symbol($0) } }
            }
            .frame(maxWidth: .infinity, alignment: .trailing)
        }
        .padding(.horizontal, Space.edge)
        .frame(height: place.bar)
    }

    private func time(_ c: WireCall) -> some View {
        Text(Date(timeIntervalSince1970: Double(c.sinceMs) / 1000), style: .timer).font(.name).monospacedDigit().lineLimit(1)
    }

    private func row(_ c: WireCall) -> some View {
        HStack(spacing: Space.gap) {
            Face(number: c.number, size: 36)
                .overlay(alignment: .bottomTrailing) { if let app = c.app { AppIcon(app: app, size: 16).offset(x: 4, y: 4) } }
            VStack(alignment: .leading, spacing: 0) {
                Text(c.name.isEmpty ? (c.number.isEmpty ? "Unknown Number" : model.name(c.number)) : c.name).font(.name).lineLimit(1)
                Text(status(c)).font(.label).foregroundStyle(Ink.soft).lineLimit(1)
            }
            Spacer(minLength: Space.gap)
            ForEach(answers(c), id: \.name) { a in
                if a.look == .quiet || c.state == .active { symbol(a, isNamed: c.state == .active) } else {
                    Button(a.name, action: a.act).buttonStyle(Press(look: a.look, radius: Space.gap, isPill: true)).measured("answer \(a.name)")
                }
            }
        }
        .padding(.horizontal, Space.edge)
        .frame(height: CallCard.Place.row)
    }

    /// Says what is going on, so that a ringing phone never looks like a call you are in.
    private func status(_ c: WireCall) -> String {
        switch c.state {
        case .ringing: c.appName == "Phone" ? "Incoming call" : "Incoming, \(c.appName)"
        case .dialing: "Calling"
        case .active: model.speakingHere ? "Talking on this Mac" : "Talking on the phone"
        case .ended, .missed: "Call ended"
        }
    }

    struct Answer {
        let name: String, symbol: String
        var look = Press.Look.quiet
        var texts: [String] = []
        let act: () -> Void
    }

    private func answers(_ c: WireCall) -> [Answer] {
        var all: [Answer] = []
        if c.can.contains(.silence) { all.append(Answer(name: "Silence", symbol: "bell.slash") { model.command(.silence) }) }
        if c.can.contains(.decline) { all.append(Answer(name: "Message", symbol: "message", texts: ["I'll call you later.", "I'm in a meeting.", "What's up?"]) {}) }
        if c.can.contains(.mute) { all.append(Answer(name: "Mute", symbol: "mic") { model.command(.mute) }) }
        if c.can.contains(.unmute) { all.append(Answer(name: "Unmute", symbol: "mic.slash.fill") { model.command(.unmute) }) }
        if model.speakingHere { all.append(Answer(name: model.mutedHere ? "Unmute" : "Mute", symbol: model.mutedHere ? "mic.slash.fill" : "mic") { model.mutedHere.toggle() }) }
        // Apple's own filter for everything but the voice. Only the user may turn it on, and it stays on.
        if model.speakingHere, AVCaptureDevice.preferredMicrophoneMode != .voiceIsolation {
            all.append(Answer(name: "Less Noise", symbol: "waveform") { AVCaptureDevice.showSystemUserInterface(.microphoneModes) })
        }
        if c.can.contains(.speakOnMac) || model.usesHeadset && c.state == .active && !model.speakingHere { all.append(Answer(name: "Use Mac", symbol: "laptopcomputer") { model.command(.speakOnMac) }) }
        if c.can.contains(.speakOnPhone) || model.usesHeadset && model.speakingHere { all.append(Answer(name: "Use Phone", symbol: "smartphone") { model.command(.speakOnPhone) }) }
        if c.can.contains(.decline) { all.append(Answer(name: "Decline", symbol: "phone.down.fill", look: .critical) { model.command(.decline) }) }
        if c.can.contains(.answer) { all.append(Answer(name: "Answer", symbol: "phone.fill", look: .solid) { model.command(.answer) }) }
        if c.can.contains(.hangUp) { all.append(Answer(name: "End", symbol: "phone.down.fill", look: .critical) { model.command(.hangUp) }) }
        return all
    }

    /// 32 by 32, with its name for the pointer and VoiceOver.
    @ViewBuilder private func symbol(_ a: Answer, isNamed: Bool = false) -> some View {
        if isNamed {
            // While talking there is room, and nobody has to guess.
            Button(action: a.act) {
                VStack(spacing: 2) {
                    Image(systemName: a.symbol).font(.symbol(14)).frame(height: 18)
                    Text(a.name).font(.hint).lineLimit(1)
                }
                .frame(width: 64, height: 44)
            }
            .buttonStyle(Press(look: a.look, radius: Space.gap)).measured("answer \(a.name)")
        } else if a.texts.isEmpty {
            SymbolButton(a.name, a.symbol, a.look, action: a.act).measured("answer \(a.name)")
        } else {
            Menu { ForEach(a.texts, id: \.self) { t in Button(t) { model.command(.decline, declineText: t) } } } label: {
                Image(systemName: a.symbol).font(.symbol()).frame(width: 32, height: 32)
            }
            .menuStyle(.button).buttonStyle(Press(look: a.look, radius: Space.gap)).menuIndicator(.hidden).fixedSize()
            .help("Decline with a message").accessibilityLabel("Decline with a message").measured("answer \(a.name)")
        }
    }
}

extension WireCall {
    /// The app that rings, when it is not the phone itself: Android's name for its notification holds it.
    var app: String? {
        let parts = id.split(separator: "|")
        return parts.count > 2 ? String(parts[1]) : nil
    }
}
