// mac/Sources/AnyPhone/Widgets.swift
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
import AppKit
import Observation
import SwiftUI

/// The phone's widgets on this Mac's desktop. They stay when AnyPhone is started again.
@MainActor @Observable
final class Widgets {
    struct Placed: Codable, Equatable {
        var slot: UInt32
        var id: String, name: String
        var width: CGFloat, height: CGFloat
        var x: CGFloat?, y: CGFloat?
        /// Whose it is. Another phone does not have it.
        var phone: String?
    }

    private(set) var available: [WireWidget] = []
    private(set) var placed: [Placed] = []
    private(set) var pictures: [UInt32: NSImage] = [:]
    private(set) var problems: [UInt32: String] = [:]
    @ObservationIgnored private var windows: [UInt32: WidgetWindow] = [:]

    init() {
        if let d = UserDefaults.standard.data(forKey: "widgets") { placed = (try? JSONDecoder().decode([Placed].self, from: d)) ?? [] }
    }

    private func save() { UserDefaults.standard.set(try? JSONEncoder().encode(placed), forKey: "widgets") }

    /// The phone is there (again) and knows of no widgets yet.
    func connected() { placed.filter { $0.phone == nil || $0.phone == Model.shared.phone?.id }.forEach(show) }

    func phoneGone() {
        windows.values.forEach { $0.close() }
        (windows, available, pictures, problems) = ([:], [], [:], [:])
    }

    func ask() { Model.shared.send(WireWidgetsWanted()) }
    func take(_ w: WireWidgets) { available = w.all.sorted { ($0.app, $0.name) < ($1.app, $1.name) } }

    func take(_ p: WireWidgetPicture) {
        problems[p.slot] = p.problem
        if let i = NSImage(data: p.png), let w = placed.first(where: { $0.slot == p.slot }) {
            i.size = NSSize(width: w.width, height: w.height)
            pictures[p.slot] = i
        }
    }

    func add(_ w: WireWidget) {
        let slot = (UInt32(1)...).first { n in !placed.contains { $0.slot == n } } ?? 1
        let p = Placed(slot: slot, id: w.id, name: w.name, width: CGFloat(min(max(w.width, 110), 640)), height: CGFloat(min(max(w.height, 110), 480)), phone: Model.shared.phone?.id)
        placed.append(p)
        save()
        show(p)
    }

    func remove(_ slot: UInt32) {
        placed.removeAll { $0.slot == slot }
        save()
        windows.removeValue(forKey: slot)?.close()
        (pictures[slot], problems[slot]) = (nil, nil)
        Model.shared.send(WireWidgetHide(slot: slot))
    }

    private func show(_ p: Placed) {
        if windows[p.slot] == nil {
            let w = WidgetWindow(p)
            windows[p.slot] = w
            w.orderFrontRegardless()
        }
        let scale = UInt32(NSScreen.main?.backingScaleFactor ?? 2)
        Model.shared.send(WireWidgetShow(slot: p.slot, id: p.id, width: UInt32(p.width), height: UInt32(p.height), scale: scale))
    }

    func moved(_ slot: UInt32, to at: CGPoint) {
        guard let i = placed.firstIndex(where: { $0.slot == slot }), placed[i].x != at.x || placed[i].y != at.y else { return }
        (placed[i].x, placed[i].y) = (at.x, at.y)
        save()
    }
}

/// Lies on the desktop, below every window, and is moved by dragging it.
private final class WidgetWindow: NSPanel, NSWindowDelegate {
    private let slot: UInt32

    init(_ p: Widgets.Placed) {
        slot = p.slot
        let room = NSScreen.main?.visibleFrame ?? .zero
        let at = CGPoint(x: p.x ?? room.maxX - p.width - 24, y: p.y ?? room.maxY - p.height - 24 - CGFloat(p.slot - 1) * 40)
        super.init(contentRect: CGRect(origin: at, size: CGSize(width: p.width, height: p.height)), styleMask: [.borderless, .nonactivatingPanel], backing: .buffered, defer: false)
        level = NSWindow.Level(Int(CGWindowLevelForKey(.desktopIconWindow)) + 1)
        collectionBehavior = [.canJoinAllSpaces, .stationary, .ignoresCycle]
        (isOpaque, hasShadow, isReleasedWhenClosed, isMovableByWindowBackground) = (false, false, false, true)
        backgroundColor = .clear
        delegate = self
        title = p.name
        contentView = NSHostingView(rootView: WidgetView(widget: p))
    }

    func windowDidMove(_ n: Notification) { Model.shared.widgets.moved(slot, to: frame.origin) }
}

private struct WidgetView: View {
    let widget: Widgets.Placed
    private let model = Model.shared

    var body: some View {
        ZStack {
            if let p = model.widgets.pictures[widget.slot] {
                Image(nsImage: p).resizable()
            } else {
                RoundedRectangle(cornerRadius: 16, style: .continuous).fill(Ink.module)
                Text(model.widgets.problems[widget.slot] ?? (model.isConnected ? "Loading \(widget.name)" : "\(widget.name) appears when the phone is connected"))
                    .font(.label).foregroundStyle(Ink.soft).multilineTextAlignment(.center).padding(Space.inside)
            }
        }
        .frame(width: widget.width, height: widget.height)
        // An old picture must not pass for a current one.
        .opacity(model.isConnected ? 1 : 0.5)
        .contentShape(.rect)
        .onTapGesture { p in
            model.send(WireWidgetTap(slot: widget.slot, x: UInt16(min(max(p.x / widget.width, 0), 1) * 65535), y: UInt16(min(max(p.y / widget.height, 0), 1) * 65535)))
        }
        .contextMenu { Button("Remove Widget") { model.widgets.remove(widget.slot) } }
        .accessibilityLabel("\(widget.name), widget from the phone")
    }
}

struct WidgetsPage: View {
    private let model = Model.shared
    @Environment(\.pageEdge) private var edge
    @State private var search = ""

    private var found: [WireWidget] {
        model.widgets.available.filter { search.isEmpty || $0.name.localizedCaseInsensitiveContains(search) }
    }

    var body: some View {
        VStack(spacing: 0) {
            PageHeader("Widgets", count: model.widgets.available.count) {
                if !model.widgets.available.isEmpty { Field("Search", text: $search, symbol: "magnifyingglass").frame(maxWidth: 200) }
            }
            if model.widgets.available.isEmpty {
                Blank("No widgets yet", "rectangle.3.group", model.isConnected ? "Asking the phone for its widgets." : "The phone's widgets appear here once it is connected.")
            } else {
                ScrollView {
                    VStack(alignment: .leading, spacing: Space.gap) {
                        if !model.widgets.placed.isEmpty {
                            Heading("On This Desktop")
                            EvenRows(narrowest: 230) {
                                ForEach(model.widgets.placed, id: \.slot) { p in
                                    row(model.widgets.available.first { $0.id == p.id }?.app ?? p.id.split(separator: "/").first.map(String.init) ?? "", p.name, model.widgets.problems[p.slot] ?? "\(Int(p.width)) x \(Int(p.height))", isWrong: model.widgets.problems[p.slot] != nil) {
                                        SymbolButton("Remove \(p.name)", "minus", .quiet) { model.widgets.remove(p.slot) }
                                    }
                                }
                            }
                            Heading("On the Phone").padding(.top, Space.edge)
                        }
                        EvenRows(narrowest: 230) {
                            ForEach(found, id: \.id) { w in
                                row(w.app, w.name, "\(w.width) x \(w.height)") {
                                    SymbolButton("Add \(w.name) to the Desktop", "plus", .solid) { model.widgets.add(w) }.disabled(!model.isConnected)
                                }
                            }
                        }
                    }
                    .padding(edge)
                }
            }
        }
        .onAppear { model.widgets.ask() }
        .onChange(of: model.isConnected) { _, on in if on { model.widgets.ask() } }
    }

    private func row(_ app: String, _ name: String, _ detail: String, isWrong: Bool = false, @ViewBuilder _ button: () -> some View) -> some View {
        Line(name) { AppIcon(app: app) } more: { Text(detail).foregroundStyle(isWrong ? Ink.signalText : Ink.soft).lineLimit(isWrong ? 2 : 1) } end: { button() }
        .module()
    }
}
