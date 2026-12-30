// mac/Sources/AnyPhone/PhoneModules.swift
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
import SwiftUI

/// The phone: what it is called, how it is connected, how full it is, and the one thing most people
/// came for. Files dropped anywhere in the window go to it, and it says so.
struct PhoneModule: View {
    let phone: Phone
    var isTarget = false

    private var isHere: Bool { phone.link == .connected }

    var body: some View {
        let s = isHere ? phone.status : nil, isLow = s.map { $0.battery <= 15 && !$0.charging } ?? false
        let all = PhoneActions.all()
        VStack(alignment: .leading, spacing: 0) {
            HStack(alignment: .top, spacing: Space.edge) {
                VStack(alignment: .leading, spacing: 0) {
                    title.frame(height: 24)
                    Text(isTarget ? "Let go to send" : isHere ? network : nearbyState ?? Model.shared.away(phone)).foregroundStyle(Ink.soft).lineLimit(1).frame(height: 20)
                        .help(isHere && Nearby.isSlow ? "This Mac is on 2.4 GHz. If your router also offers 5 GHz, choose that in the Wi-Fi menu: pictures and calls have more room there." : "")
                }
                Spacer(minLength: 0)
                if let s {
                    VStack(alignment: .trailing, spacing: 0) {
                        Readout(text: "\(s.battery)%", size: 20, color: isLow ? Ink.signalText : Ink.ink).frame(height: 24)
                        Text(s.charging ? "Charging" : isLow ? "Battery low" : "Battery").foregroundStyle(isLow ? Ink.signalText : Ink.soft).lineLimit(1).frame(height: 20)
                    }
                    .fixedSize()
                }
            }
            Spacer(minLength: Space.inside)
            if let s {
                Segments(value: Double(s.battery) / 100, color: isLow ? Ink.signalText : Ink.ink)
            } else {
                Text(isHere ? "Asking the phone how it is." : "It connects by itself on the same Wi-Fi.").foregroundStyle(Ink.soft).lineLimit(1)
            }
            Spacer(minLength: Space.inside)
            // In the narrow panel the bell stands without its word, so that no other word is cut.
            ViewThatFits(in: .horizontal) {
                buttons(all, hasWords: true)
                buttons(all, hasWords: false)
            }
        }
        .module(isTarget ? Ink.inset : Ink.module)
        .accessibilityElement(children: .contain)
        .accessibilityLabel("\(phone.name), \(isHere ? network : Model.shared.away(phone).lowercased())")
    }

    private func buttons(_ all: [String: ModuleAction], hasWords: Bool) -> some View {
        HStack(spacing: Space.gap) {
            if !isHere, nearby.canReach(phone) {
                Button { nearbyState == nil ? nearby.start() : nearby.stop() } label: { Text(nearbyState == nil ? "Connect Without Wi-Fi" : "Cancel").font(.name).lineLimit(1).frame(maxWidth: .infinity, minHeight: 36) }
                    .buttonStyle(Press(look: nearbyState == nil ? .solid : .quiet, radius: Space.gap)).help("Joins a small network of the phone. This Mac has no internet meanwhile.")
            } else if let a = all["Screen"] { button("Show Screen", a, .solid).frame(minWidth: 128, maxWidth: .infinity) }
            if let a = all["Find"] {
                if hasWords { button(a.title, a, a.isLive ? .critical : .quiet).frame(width: 96) } else {
                    Button(action: a.act) { Image(systemName: a.symbol).font(.symbol()).frame(width: 40, height: 36) }.buttonStyle(Press(look: a.isLive ? .critical : .quiet, radius: Space.gap)).help(a.title).accessibilityLabel(a.title).disabled(!a.isEnabled)
                }
            }
            if isHere {
                Button { Model.shared.part(phone, true) } label: { Text("Disconnect").font(.name).lineLimit(1).frame(width: 96, height: 36) }
                    .buttonStyle(Press(look: .quiet, radius: Space.gap)).help("Stays paired. Choose Connect here or on the phone to go on.")
            }
        }
    }

    /// With several phones the name is where to choose another.
    @ViewBuilder private var title: some View {
        let model = Model.shared, others = model.phones.filter { $0.number != phone.number }
        if others.isEmpty { Text(phone.name).font(.display).lineLimit(1) } else {
            Menu {
                ForEach(others) { p in
                    Button(p.link == .parted ? "Connect \(p.name)" : "\(p.name), \(model.away(p).lowercased())") { model.part(p, false) }.disabled(p.link != .parted)
                }
                Divider()
                Button("Add Phone…") { Windows.showPairing() }
            } label: {
                HStack(spacing: Space.half) {
                    Text(phone.name).font(.display).lineLimit(1)
                    Image(systemName: "chevron.up.chevron.down").font(.symbol(12)).foregroundStyle(Ink.soft)
                }
            }
            .menuStyle(.button).buttonStyle(.plain).menuIndicator(.hidden).help("Choose Another Phone")
        }
    }

    private func button(_ title: String, _ a: ModuleAction, _ look: Press.Look) -> some View {
        Button(action: a.act) { Label(title, systemImage: a.symbol).font(.name).lineLimit(1).frame(maxWidth: .infinity, minHeight: 36) }
            .buttonStyle(Press(look: look, radius: Space.gap)).disabled(!a.isEnabled).help(a.help ?? title)
    }

    private var nearby: Nearby { Model.shared.nearby }
    private var nearbyState: String? { if case .busy(let what) = nearby.state { what } else { nil } }

    private var network: String {
        if nearby.state == .on { return "Connected, without Wi-Fi" }
        if Nearby.isSlow { return "Connected, on slow Wi-Fi" }
        return switch phone.status?.network {
        case .wifi: "Connected, on Wi-Fi"
        case .mobile5g: "Connected, on 5G"
        case .mobile4g: "Connected, on 4G"
        default: "Connected"
        }
    }
}

/// No phone is connected: the ones there are, each with its way back, and the way to a new one.
struct PhoneList: View {
    private let model = Model.shared
    private var nearby: Nearby { model.nearby }
    private var busy: String? { if case .busy(let what) = nearby.state { what } else { nil } }

    var body: some View {
        let first = model.phones.first { $0.link == .parted && model.calling != $0.number }
        VStack(spacing: Space.gap) {
            VStack(spacing: 0) {
                ForEach(model.phones) { p in
                    if p.number != model.phones.first?.number { Hairline() }
                    row(p, p.number == first?.number ? .solid : .quiet)
                }
            }
            .padding(.horizontal, Space.edge)
            .padding(.vertical, Space.half)
            .background(Ink.module, in: .rect(cornerRadius: 16, style: .continuous))
            Button { Windows.showPairing() } label: { Text("Add Phone").font(.name).frame(maxWidth: .infinity, minHeight: 36) }
                .buttonStyle(Press(look: first == nil ? .solid : .quiet, radius: Space.gap))
        }
    }

    private func row(_ p: Phone, _ look: Press.Look) -> some View {
        let isNear = p.link != .parted && nearby.canReach(p)
        return HStack(spacing: Space.inside) {
            VStack(alignment: .leading, spacing: 2) {
                Text(p.name).font(.name).lineLimit(1)
                Text(isNear ? busy ?? model.away(p) : model.away(p)).font(.label).foregroundStyle(Ink.soft).lineLimit(1)
            }
            Spacer(minLength: 0)
            if p.link == .parted, model.calling != p.number {
                Button("Connect") { model.part(p, false) }.buttonStyle(Press(look: look, radius: Space.gap, isPill: true)).accessibilityLabel("Connect \(p.name)")
            } else if isNear {
                Button(busy == nil ? "Without Wi-Fi" : "Cancel") { busy == nil ? nearby.start(p) : nearby.stop() }.buttonStyle(.quiet).fixedSize()
                    .help("Joins a small network of the phone. This Mac has no internet meanwhile.")
            }
        }
        .frame(minHeight: 56)
    }
}

private struct Art: View {
    private let model = Model.shared

    var body: some View {
        Group {
            if let a = model.art { Image(nsImage: a).resizable().scaledToFill() } else {
                Image(systemName: "music.note").font(.symbol(16)).foregroundStyle(Ink.soft).frame(maxWidth: .infinity, maxHeight: .infinity).background(Ink.inset)
            }
        }
        .frame(width: 36, height: 36)
        .clipShape(.rect(cornerRadius: 8, style: .continuous))
        .accessibilityHidden(true)
    }
}

/// Something that needs a decision or an explanation. Stays until it is dealt with.
struct Notice: View {
    let text: String
    var fix: (name: String, act: () -> Void)?
    var close: (() -> Void)?

    var body: some View {
        HStack(alignment: .center, spacing: Space.inside) {
            Image(systemName: "exclamationmark.triangle.fill").font(.symbol()).foregroundStyle(Ink.signalText).accessibilityLabel("Problem")
            Text(text).fixedSize(horizontal: false, vertical: true).textSelection(.enabled).frame(maxWidth: .infinity, alignment: .leading)
            if let fix { Button(fix.name, action: fix.act).buttonStyle(.quiet).fixedSize() }
            if let close { SymbolButton("Hide", "xmark", action: close) }
        }
        .padding(.leading, Space.edge)
        .padding(.trailing, close == nil ? Space.edge : Space.gap)
        .padding(.vertical, Space.gap)
        .frame(maxWidth: .infinity, minHeight: 48)
        .background(Ink.module, in: .rect(cornerRadius: 16, style: .continuous))
    }

    @MainActor static var current: Notice? {
        let model = Model.shared
        if let p = model.problem { return Notice(text: p) { model.problem = nil } }
        if model.areNotificationsOff { return Notice(text: "macOS hides the phone's notifications.", fix: ("Allow…", Notifier.openSettings)) }
        return nil
    }
}

struct AppIcon: View {
    let app: String
    var size: CGFloat = 36
    private let model = Model.shared

    var body: some View {
        Group {
            if let i = model.icons[app] { Image(nsImage: i).resizable() } else { RoundedRectangle(cornerRadius: size / 4, style: .continuous).fill(Ink.inset) }
        }
        .frame(width: size, height: size)
        .accessibilityHidden(true)
        .onAppear { model.wantIcon(app) }
    }
}

/// What goes on, newest first, in rows of one height: what plays, the last message, a page to read
/// on, files on their way, notifications.
struct Feed: View {
    enum Item: Identifiable {
        case music(WireNowPlaying), message(Conversation), page(WirePage), transfer(Transfer), note(WireNotification)

        var id: String {
            switch self {
            case .music: "music"
            case .message: "message"
            case .page: "page"
            case .transfer(let t): "transfer \(t.id)"
            case .note(let n): n.key
            }
        }
    }

    @MainActor static var all: [Item] {
        let model = Model.shared
        var all: [Item] = []
        if model.isConnected, let n = model.playing { all.append(.music(n)) }
        all += model.transfers.map { .transfer($0) }
        if model.isConnected, let p = model.pages.onPhone { all.append(.page(p)) }
        if let c = model.sortedConversations.first(where: { $0.last?.outgoing == false }), c.last?.whenMs ?? 0 > model.clearedMs { all.append(.message(c)) }
        return all + model.notifications.map { .note($0) }
    }

    /// Fills this height; otherwise as high as its rows.
    var height: CGFloat?
    /// Without a height: at most so many rows.
    var limit = 6
    var hasVolume = true
    private let model = Model.shared
    private static let head: CGFloat = 40, volume: CGFloat = 40, low: CGFloat = 64, high: CGFloat = 96

    var body: some View {
        let all = Self.all, hasSlider = hasVolume && model.isConnected && model.playing != nil
        let free = height.map { $0 - Space.gap * 2 - Self.head - (hasSlider ? Self.volume : 0) }
        let room = free.map { max(Int($0 / Self.low), 1) } ?? limit
        let shown = Array(all.count > room ? all.prefix(room - 1) : all[...]), rows = min(all.count, room)
        // What is there shares the height, as far as that still looks like a list.
        let each = free.map { min(max(($0 / CGFloat(max(rows, 1))).rounded(.down), Self.low), Self.high) } ?? Self.low
        VStack(spacing: 0) {
            if all.isEmpty {
                Blank("Nothing new", "tray", model.isConnected ? "Music, messages and notifications from the phone appear here." : "What happens on the phone appears here once it is reachable.")
            } else {
                HStack {
                    Heading("Latest")
                    if model.notifications.contains(where: { !$0.ongoing }) || all.contains(where: { $0.id == "message" }) {
                        Button("Clear") { model.clearLatest() }.buttonStyle(.quiet).help("Clears the notifications here and on the phone")
                    }
                }
                .padding(.horizontal, Space.gap)
                .frame(height: Self.head, alignment: .top)
                ForEach(Array(shown.enumerated()), id: \.element.id) { i, item in
                    row(item).frame(height: each)
                    if case .music = item, hasSlider, let n = model.playing {
                        HStack(spacing: Space.inside) {
                            Image(systemName: "speaker.wave.2").font(.symbol(12)).foregroundStyle(Ink.soft).frame(width: 36).accessibilityHidden(true)
                            SegmentSlider(title: "Volume", value: Double(n.volume)) { model.media(.volume, value: UInt64($0)) }
                        }
                        .padding(.horizontal, Space.gap)
                        .frame(height: Self.volume, alignment: .top)
                    }
                    if i + 1 < rows { line }
                }
                if all.count > room {
                    Button { Windows.show(.notifications) } label: {
                        Text("Show \(all.count - shown.count) More").font(.name).frame(maxWidth: .infinity, maxHeight: .infinity)
                    }
                    .buttonStyle(Press(look: .bare, radius: 8))
                    .frame(height: height == nil ? 44 : each - 1)
                }
                if height != nil { Spacer(minLength: 0) }
            }
        }
        .padding(Space.gap)
        .frame(maxWidth: .infinity)
        .frame(height: height)
        .background(Ink.module, in: .rect(cornerRadius: 16, style: .continuous))
    }

    private var line: some View { Hairline().padding(.horizontal, Space.gap).padding(.top, -1) }

    @ViewBuilder private func row(_ item: Item) -> some View {
        switch item {
        case .music(let n):
            Line(n.title) { Art() } more: { Text(n.artist.isEmpty ? n.appName : n.artist).lineLimit(1) } end: {
                HStack(spacing: 0) {
                    SymbolButton("Previous", "backward.fill") { model.media(.previous) }
                    SymbolButton(n.playing ? "Pause" : "Play", n.playing ? "pause.fill" : "play.fill", .solid) { model.media(.toggle) }.padding(.horizontal, Space.half)
                    SymbolButton("Next", "forward.fill") { model.media(.next) }
                }
                // Its drawing is wider than other symbols.
                .padding(.trailing, -5)
            }
            .padding(.horizontal, Space.gap)
        case .message(let c):
            let l = c.last
            link({ Windows.place.conversation = c.id; Windows.show(.messages) }) {
                Line(c.numbers.map(model.name).joined(separator: ", "), l.map { when($0.whenMs) }) { Face(number: c.numbers.first ?? "") } more: {
                    Text(l.map { $0.body.isEmpty && !$0.pictures.isEmpty ? "Picture" : $0.body } ?? "").lineLimit(1)
                }
            }
        case .page(let p):
            link({ if let u = URL(string: p.url) { NSWorkspace.shared.open(u) } }) {
                Line(p.title.isEmpty ? WebPages.site(p) : p.title) { Sign("safari") } more: { Text("Open on the phone, \(WebPages.site(p))").lineLimit(1) }
            }
            .help("Open on This Mac")
        case .transfer(let t):
            let part = Double(t.done) / Double(max(t.size, 1))
            Line(t.name, "\(Int(part * 100))%") { Sign(t.incoming ? "arrow.down" : "arrow.up") } more: {
                Text("\(t.incoming ? "Receiving" : "Sending") \(t.size.formatted(.byteCount(style: .file)))").lineLimit(1)
                Segments(value: part, height: 4).padding(.top, 2)
            }
            .padding(.horizontal, Space.gap)
            .accessibilityElement(children: .combine)
        case .note(let n):
            HStack(spacing: 0) {
                link({ Windows.show(.notifications) }) {
                    Line(n.title.isEmpty ? n.appName : n.title, n.brief == nil && n.code == nil ? when(n.whenMs) : nil) { AppIcon(app: n.app) } more: {
                        Text(n.text.isEmpty ? n.appName : n.text).lineLimit(1)
                        if let p = n.progress { Segments(value: Double(p) / 100, height: 4).padding(.top, 2).accessibilityElement().accessibilityLabel("\(p) percent") }
                    }
                }
                if let c = n.code {
                    Button("Copy \(c)") { model.clipboard.copy(ClipItem(text: c, image: nil, fromPhone: true)) }.buttonStyle(.quiet).lineLimit(1).fixedSize().padding(.horizontal, Space.gap)
                } else if let b = n.brief, !b.isEmpty {
                    Readout(text: b, size: 17).frame(maxWidth: 96, alignment: .trailing).padding(.horizontal, Space.gap)
                }
            }
            .contextMenu {
                Button("Dismiss") { model.dismiss(n) }
                Button("Turn Off for \(n.appName)") { Notifier.shared.muted.insert(n.app) }
            }
        }
    }

    private func link(_ act: @escaping () -> Void, @ViewBuilder _ label: () -> some View) -> some View {
        Button(action: act) { label().padding(.horizontal, Space.gap).frame(maxWidth: .infinity, maxHeight: .infinity) }
            .buttonStyle(Press(look: .bare, radius: 8))
            .padding(.vertical, 2)
    }
}

func when(_ ms: UInt64) -> String {
    let d = Date(timeIntervalSince1970: Double(ms) / 1000)
    if Calendar.current.isDateInToday(d) { return d.formatted(date: .omitted, time: .shortened) }
    return d.formatted(.dateTime.day().month(.abbreviated))
}
