// mac/Sources/AnyPhone/NoteCard.swift
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
import AppKit
import SwiftUI

/// A notification of the phone, in the place where a call appears. macOS shows every banner with the icon of
/// the app that sends it, which would always be AnyPhone; here it is the app it comes from.
@MainActor
@Observable
final class NoteCard {
    static let shared = NoteCard()
    static let setting = "noteCard"
    static var isOn: Bool { UserDefaults.standard.object(forKey: setting) as? Bool ?? true }

    private(set) var note: WireNotification?
    @ObservationIgnored private var panel: Typing?
    @ObservationIgnored private var end: Task<Void, Never>?
    @ObservationIgnored private var isHeld = false

    static let width: CGFloat = 440, row: CGFloat = 84
    private static let stays = Duration.seconds(6)

    /// Only for an answer does it take the keyboard.
    private final class Typing: CallCard.Hanging {
        override var canBecomeKey: Bool { true }
    }

    /// False when it is not wanted, or a call is there: then macOS shows it.
    func show(_ n: WireNotification) -> Bool {
        guard Self.isOn, Model.shared.call == nil else { return false }
        // Somebody is typing an answer to the one before.
        guard !(isHeld && note?.key != n.key && panel?.isKeyWindow == true) else { return false }
        note = n
        if panel == nil {
            let p = Typing(contentRect: frame(isOpen: false), styleMask: [.nonactivatingPanel, .borderless], backing: .buffered, defer: false)
            p.title = "Notification"
            p.level = .statusBar
            p.collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary, .stationary]
            p.isReleasedWhenClosed = false
            p.becomesKeyOnlyIfNeeded = true
            p.isOpaque = false
            p.backgroundColor = .clear
            p.hasShadow = false
            p.appearance = NSAppearance(named: .darkAqua)
            let v = NSHostingView(rootView: NoteView(place: CallCard.place))
            v.sizingOptions = []
            p.contentView = v
            panel = p
        }
        panel?.orderFrontRegardless()
        move(to: frame(isOpen: true))
        wait()
        return true
    }

    /// Stays while the pointer is on it or something is being typed.
    func hold(_ on: Bool) {
        isHeld = on
        on ? end?.cancel() : wait()
    }

    func type() {
        hold(true)
        panel?.makeKey()
    }

    func gone(_ key: String) { if note?.key == key { leave() } }

    func leave() {
        end?.cancel()
        isHeld = false
        guard let p = panel else { return }
        panel = nil
        NSAnimationContext.runAnimationGroup({ c in
            c.duration = 0.15
            c.timingFunction = CAMediaTimingFunction(name: .easeOut)
            p.animator().alphaValue = 0
        }, completionHandler: { MainActor.assumeIsolated { p.close() } })
    }

    private func wait() {
        end?.cancel()
        guard !isHeld else { return }
        end = Task { [weak self] in
            try? await Task.sleep(for: Self.stays)
            if !Task.isCancelled { self?.leave() }
        }
    }

    private func frame(isOpen: Bool) -> NSRect {
        let notch = CallCard.place.notch.height, h = isOpen ? notch + Self.row : max(notch, 1)
        guard let s = CallCard.screen else { return NSRect(x: 0, y: 0, width: Self.width, height: h) }
        let top = notch > 0 ? s.frame.maxY : s.visibleFrame.maxY - 8
        return NSRect(x: s.frame.midX - Self.width / 2, y: top - h, width: Self.width, height: h)
    }

    private func move(to r: NSRect) {
        guard let p = panel, p.frame != r else { return }
        if NSWorkspace.shared.accessibilityDisplayShouldReduceMotion { return p.setFrame(r, display: true) }
        NSAnimationContext.runAnimationGroup { c in
            c.duration = 0.2
            c.timingFunction = CAMediaTimingFunction(name: .easeOut)
            p.animator().setFrame(r, display: true)
        }
    }
}

struct NoteView: View {
    let place: CallCard.Place
    private let model = Model.shared, card = NoteCard.shared
    @State private var replying: Int?
    @State private var reply = ""

    var body: some View {
        let hasNotch = place.notch.height > 0
        VStack(spacing: 0) {
            Color.clear.frame(height: place.notch.height)
            if let n = card.note { row(n) }
            Spacer(minLength: 0)
        }
        .frame(minWidth: 0, maxWidth: .infinity, minHeight: 0, maxHeight: .infinity, alignment: .top)
        .clipped()
        .font(.words)
        .symbolRenderingMode(.monochrome)
        .foregroundStyle(Ink.ink)
        .background(.black, in: UnevenRoundedRectangle(topLeadingRadius: hasNotch ? 0 : 16, bottomLeadingRadius: 16, bottomTrailingRadius: 16, topTrailingRadius: hasNotch ? 0 : 16, style: .continuous))
        .onHover { if replying == nil { card.hold($0) } }
        .onChange(of: card.note?.key) { (replying, reply) = (nil, "") }
    }

    private func row(_ n: WireNotification) -> some View {
        HStack(spacing: Space.gap) {
            // The whole of it opens the app, as with a banner; the buttons do what they say.
            Button { open(n) } label: {
                HStack(spacing: Space.gap) {
                    AppIcon(app: n.app, size: 40)
                    VStack(alignment: .leading, spacing: 0) {
                        Text(n.title.isEmpty ? n.appName : n.title).font(.name).lineLimit(1)
                        if replying == nil { Text(n.text.isEmpty ? n.appName : n.text).font(.label).foregroundStyle(Ink.soft).lineLimit(2).multilineTextAlignment(.leading) }
                    }
                    if replying == nil { Spacer(minLength: 0) }
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("\(n.appName), \(n.title), \(n.text)")
            .accessibilityHint("Opens it on the phone and shows the phone here")
            if let i = replying {
                Field("Reply", text: $reply) { send(n, i) }.onExitCommand { stop() }
                Button("Send") { send(n, i) }.buttonStyle(Press(look: .solid, radius: Space.gap, isPill: true)).disabled(reply.isEmpty)
            } else {
                if let code = n.code {
                    button("Copy \(code)", .solid) { model.clipboard.copy(ClipItem(text: code, image: nil, fromPhone: true)); card.leave() }
                } else if let (i, a) = n.actions.enumerated().first(where: { !$0.element.title.isEmpty }) {
                    button(a.title, .quiet) {
                        if a.reply { replying = i; card.type() } else { model.act(n.key, action: i); card.leave() }
                    }
                }
                SymbolButton("Dismiss", "xmark") { model.dismiss(n); card.leave() }
            }
        }
        .padding(.horizontal, Space.edge)
        .frame(height: NoteCard.row)
    }

    private func button(_ title: String, _ look: Press.Look, act: @escaping () -> Void) -> some View {
        AtMost(width: 150) {
            Button(action: act) { Text(title).lineLimit(1) }.buttonStyle(Press(look: look, radius: Space.gap, isPill: true)).measured("note button")
        }
    }

    private func open(_ n: WireNotification) {
        model.openOnPhone(n.key)
        card.leave()
    }

    private func send(_ n: WireNotification, _ i: Int) {
        guard !reply.isEmpty else { return }
        model.act(n.key, action: i, reply: reply)
        stop()
        card.leave()
    }

    private func stop() {
        (replying, reply) = (nil, "")
        card.hold(false)
    }
}

/// As wide as its words, and never wider than this. A frame with a largest width would take all of it.
private struct AtMost: Layout {
    let width: CGFloat

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        guard let v = subviews.first else { return .zero }
        return v.sizeThatFits(.init(width: min(v.sizeThatFits(.unspecified).width, width), height: proposal.height))
    }

    func placeSubviews(in r: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        subviews.first?.place(at: r.origin, proposal: .init(r.size))
    }
}
