// mac/Sources/AnyPhone/MainView.swift
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
import SwiftUI

/// Sidebar and page. Symbols alone are guessed wrong too often, so the sidebar keeps its words in
/// every window.
struct MainView: View {
    @Bindable var place: Windows.Place
    private let model = Model.shared

    var body: some View {
        GeometryReader { g in
            HStack(spacing: 0) {
                // Every page is about the phone in use. Without one there is only one thing to do.
                if model.inUse != nil {
                    Sidebar(place: place)
                    Rectangle().fill(Ink.line).frame(width: 1).accessibilityHidden(true)
                }
                Group {
                    if model.inUse == nil { NoPhone() } else { page }
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .environment(\.pageEdge, g.size.width < 720 ? Space.edge : Space.page)
            }
        }
        .ignoresSafeArea()
        .paper()
        .dropDestination(for: URL.self) { urls, _ in
            model.sendFiles(urls)
            return !urls.isEmpty
        } isTargeted: { model.isDropTarget = $0 }
    }

    @ViewBuilder private var page: some View {
        switch place.page ?? .phone {
        case .phone: PhonePage()
        case .messages: MessagesPage(place: place)
        case .calls: CallsPage()
        case .apps: AppsPage()
        case .widgets: WidgetsPage()
        case .notifications: NotificationsPage()
        case .photos: PhotosPage()
        case .files: FilesPage()
        case .clipboard: ClipboardPage()
        }
    }
}

private struct Sidebar: View {
    @Bindable var place: Windows.Place
    private let model = Model.shared
    @FocusState private var isFocused: Bool

    var body: some View {
        VStack(spacing: Space.half) {
            VStack(spacing: Space.half) {
                ForEach(Page.allCases) { item($0) }
            }
            .marksItself()
            .focusable(interactions: .edit)
            .focused($isFocused)
            .focusEffectDisabled()
            .onMoveCommand { d in
                let all = Page.allCases, i = all.firstIndex(of: place.page ?? .phone) ?? 0
                if d == .down { place.page = all[min(i + 1, all.count - 1)] }
                if d == .up { place.page = all[max(i - 1, 0)] }
            }
            Spacer(minLength: Space.gap)
            if let p = model.phone { status(p) }
        }
        .padding(Space.gap)
        // Below the three window buttons.
        .padding(.top, 36)
        .frame(width: 184)
        .background(Ink.surface)
    }

    private func item(_ p: Page) -> some View {
        let on = (place.page ?? .phone) == p, count = p == .notifications ? model.notifications.count : 0
        return Button { place.page = p } label: {
            HStack(spacing: 0) {
                Image(systemName: p.symbol).font(.symbol()).frame(width: 24).padding(.trailing, Space.gap)
                Text(p.title).font(on ? .name : .words).lineLimit(1)
                Spacer(minLength: Space.half)
                if count > 0 { Text(count > 99 ? "99+" : "\(count)").font(.meta).foregroundStyle(on ? Ink.onInk : Ink.soft).fixedSize() }
            }
            .padding(.horizontal, Space.gap)
            .frame(maxWidth: .infinity, minHeight: 32)
        }
        .buttonStyle(Press(look: on ? .solid : .bare, radius: 8))
        .ring(isFocused && on, radius: 8)
        .help(p.title)
        .accessibilityLabel(p.title)
        .accessibilityAddTraits(on ? .isSelected : [])
    }

    /// How the phone is doing, on every page.
    private func status(_ p: Phone) -> some View {
        let s = p.link == .connected ? p.status : nil
        return Button { place.page = .phone } label: {
            HStack(spacing: Space.gap) {
                Image(systemName: "smartphone").font(.symbol(16)).frame(width: 24)
                VStack(alignment: .leading, spacing: 0) {
                    Text(p.name).font(.name).lineLimit(1)
                    Text(s.map { "\($0.battery)%\($0.charging ? ", charging" : "")" } ?? (p.link == .connected ? "Connected" : model.away(p))).font(.label).foregroundStyle(Ink.soft).lineLimit(1)
                }
                Spacer(minLength: 0)
            }
            .padding(Space.gap)
            .frame(maxWidth: .infinity, minHeight: 52)
        }
        .buttonStyle(ModuleStyle())
        .help(p.name)
        .accessibilityLabel("\(p.name), \(s.map { "battery \($0.battery) percent" } ?? model.away(p).lowercased())")
    }
}

/// The first thing to see while no phone is connected.
private struct NoPhone: View {
    private let model = Model.shared

    var body: some View {
        VStack(spacing: 0) {
            HStack {
                Spacer()
                SettingsLink { Image(systemName: "gearshape").font(.symbol()).frame(width: 32, height: 32) }
                    .buttonStyle(Press(look: .bare)).help("Settings").accessibilityLabel("Settings")
            }
            .padding(.horizontal, Space.edge)
            .frame(height: 55)
            if let n = Notice.current { n.frame(maxWidth: 480).padding(.horizontal, Space.edge) }
            if model.phones.isEmpty { first } else {
                Blank("No phone connected", "smartphone", "A phone connects by itself on the same Wi-Fi, unless you disconnected it.") {
                    PhoneList().frame(maxWidth: 400)
                }
            }
        }
    }

    private var first: some View {
        Blank("No phone yet", "smartphone", "Your phone's screen, messages, calls and files appear here once it is added. It takes about a minute.") {
            Button("Add Phone") { Windows.showPairing() }.buttonStyle(.solid).keyboardShortcut(.defaultAction)
        }
    }
}

// MARK: - Phone

/// On the left the phone and all it can do from here, in named groups of four; beside it what goes
/// on. Both sides begin and end on the same line. In a narrow window they lie below each other.
struct PhonePage: View {
    static let groups: [(title: String, names: [String])] = [
        ("Use with This Mac", ["Display", "Camera", "Mic", "Beside"]),
        ("Send and Capture", ["Send", "Photo", "Scan", "Sketch"]),
        ("On the Phone", ["Ringer", "Quiet", "Torch", "Lock"]),
    ]
    /// The least the phone needs, and what a heading takes with the space around it.
    static let low: CGFloat = 148, heading: CGFloat = 48
    /// Room for the symbol, the name and what it does.
    static let tile: CGFloat = 82
    private let model = Model.shared
    @Environment(\.pageEdge) private var edge

    var body: some View {
        VStack(spacing: 0) {
            PageHeader("Phone") {
                SymbolButton("Add Phone", "plus") { Windows.showPairing() }
                SettingsLink { Image(systemName: "gearshape").font(.symbol()).frame(width: 32, height: 32) }
                    .buttonStyle(Press(look: .bare)).help("Settings").accessibilityLabel("Settings").flush()
            }
            if let n = Notice.current { n.padding([.horizontal, .top], edge) }
            GeometryReader { g in
                ScrollView {
                    Group {
                        if g.size.width >= 696 { beside(g.size.height - edge * 2) } else { below }
                    }
                    .padding(edge)
                    .frame(maxWidth: 1200 + edge * 2)
                    .frame(maxWidth: .infinity)
                }
            }
        }
    }

    /// Tiles grow with the window first, then the phone.
    private func beside(_ height: CGFloat) -> some View {
        let n = CGFloat(Self.groups.count)
        let tile = min(max(((height - Self.low) / n - Self.heading).rounded(.down), Self.tile), 128)
        let top = min(max(height - n * (Self.heading + tile), Self.low), 320)
        return HStack(alignment: .top, spacing: Space.page) {
            controls(top, tile)
            Feed(height: top + n * (Self.heading + tile)).measured("feed")
        }
    }

    private var below: some View {
        VStack(spacing: Space.page) {
            controls(Self.low, Self.tile)
            Feed().measured("feed")
        }
    }

    private func controls(_ top: CGFloat, _ tile: CGFloat) -> some View {
        VStack(spacing: Space.page) {
            if let p = model.phone { PhoneModule(phone: p, isTarget: model.isDropTarget).frame(height: top).measured("phone") }
            ForEach(Self.groups, id: \.title) { g in
                VStack(spacing: Space.gap) {
                    Heading(g.title)
                    Board(plan: Plan(["abcd"]), actions: PhoneActions.tiles(g.names), height: tile, showsHints: true)
                }
            }
        }
        .frame(maxWidth: .infinity)
    }
}

struct Face: View {
    let number: String
    var size: CGFloat = 36
    private let model = Model.shared

    var body: some View {
        let c = model.contact(number)
        Group {
            if let d = c?.photo, let i = NSImage(data: d) {
                Image(nsImage: i).resizable().scaledToFill()
            } else {
                Group {
                    if let first = c?.name.first { Text(String(first).uppercased()).font(.custom("SpaceGrotesk-Bold", fixedSize: size * 0.44)) } else { Image(systemName: "person.fill").font(.symbol(size * 0.4)) }
                }
                .foregroundStyle(Ink.ink)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .background(Ink.inset)
            }
        }
        .frame(width: size, height: size)
        .clipShape(.circle)
        .accessibilityHidden(true)
    }
}

// MARK: - Messages

struct Draft: Equatable {
    var text = ""
    var picture: Data?
    var isEmpty: Bool { picture == nil && text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
}

struct MessagesPage: View {
    @Bindable var place = Windows.place
    private let model = Model.shared
    @Environment(\.pageEdge) private var edge
    @State private var search = ""
    @FocusState private var isFocused: Bool
    private static let end = "end"

    private var list: [Conversation] {
        model.sortedConversations.filter { c in
            search.isEmpty || c.numbers.contains { model.name($0).localizedCaseInsensitiveContains(search) || $0.contains(search) }
                || c.messages.contains { $0.body.localizedCaseInsensitiveContains(search) }
        }
    }

    var body: some View {
        GeometryReader { g in
            let isWide = g.size.width >= 560, isAlone = !isWide && place.conversation != nil && !model.conversations.isEmpty
            VStack(spacing: 0) {
                // One name at the top: the page's, or the one of the conversation that fills it.
                if !isAlone {
                    PageHeader("Messages", count: model.conversations.count) {
                        if !model.conversations.isEmpty { Field("Search", text: $search, symbol: "magnifyingglass").frame(maxWidth: 200) }
                        SymbolButton("New Message", "square.and.pencil") { place.isWriting = true }.disabled(!model.isConnected).flush()
                    }
                }
                if model.conversations.isEmpty {
                    Blank("No messages", "message", model.isConnected ? "On the phone, turn on Texts in AnyPhone." : "The phone's messages appear here once it is connected.")
                } else if isWide {
                    HStack(spacing: 0) {
                        conversations.frame(width: min(max(g.size.width * 0.34, 240), 320))
                        Rectangle().fill(Ink.line).frame(width: 1).accessibilityHidden(true)
                        thread(isAlone: false)
                    }
                    // Beside the list there is always one open.
                    .onAppear { if place.conversation == nil { place.conversation = list.first?.id } }
                } else if place.conversation != nil {
                    thread(isAlone: true)
                } else {
                    conversations
                }
            }
        }
        .sheet(isPresented: $place.isWriting) { NewMessage() }
        .onChange(of: place.conversation, initial: true) { _, id in
            if let id { model.send(WireSmsHistory(thread: id, beforeMs: 0, limit: 200)) }
        }
    }

    private var conversations: some View {
        ScrollViewReader { proxy in
            ScrollView {
                LazyVStack(spacing: 2) {
                    ForEach(list) { row($0).id($0.id) }
                }
                .padding(.vertical, Space.gap)
                // The rows' own ground reaches a little further, so that their pictures stand below the page's name.
                .padding(.leading, edge - Space.gap)
                .padding(.trailing, Space.gap)
                .marksItself()
            }
            .focusable(interactions: .edit)
            .focused($isFocused)
            .focusEffectDisabled()
            .onMoveCommand { d in
                guard d == .up || d == .down else { return }
                let i = list.firstIndex { $0.id == place.conversation } ?? -1, to = min(max(i + (d == .down ? 1 : -1), 0), list.count - 1)
                guard list.indices.contains(to) else { return }
                place.conversation = list[to].id
                proxy.scrollTo(list[to].id)
            }
        }
    }

    private func row(_ c: Conversation) -> some View {
        let on = c.id == place.conversation
        return Button { place.conversation = c.id } label: {
            Line(title(c), when(c.last?.whenMs ?? 0), isOn: on) { Face(number: c.numbers.first ?? "") } more: { Text(preview(c)).lineLimit(1) }
                .padding(Space.gap)
                .frame(maxWidth: .infinity, minHeight: 56)
        }
        .buttonStyle(Press(look: on ? .solid : .bare, radius: 8))
        .ring(isFocused && on, radius: 8)
        .accessibilityAddTraits(on ? .isSelected : [])
    }

    /// What was begun and not sent comes first.
    private func preview(_ c: Conversation) -> String {
        if let d = model.drafts[c.id], !d.isEmpty { return "Draft: \(d.text)" }
        guard let l = c.last else { return "" }
        return l.body.isEmpty && !l.pictures.isEmpty ? "Picture" : l.body
    }

    private func title(_ c: Conversation) -> String { c.numbers.map(model.name).joined(separator: ", ") }

    @ViewBuilder private func thread(isAlone: Bool) -> some View {
        if let id = place.conversation, let c = model.conversations[id] {
            VStack(spacing: 0) {
                HStack(spacing: Space.gap) {
                    if isAlone { SymbolButton("All Messages", "chevron.left") { place.conversation = nil } }
                    Text(title(c)).font(.name).lineLimit(1)
                    if let n = c.numbers.first, c.numbers.count == 1, model.name(n) != n { Text(n).font(.meta).foregroundStyle(Ink.soft).lineLimit(1) }
                    Spacer(minLength: 0)
                    if let n = c.numbers.first, c.numbers.count == 1 { SymbolButton("Call \(title(c))", "phone") { model.dial(n) }.disabled(!model.isConnected).flush() }
                }
                .padding(.leading, isAlone ? Space.gap : Space.edge)
                .padding(.trailing, edge)
                .frame(height: isAlone ? 55 : 47)
                Hairline()
                ScrollViewReader { proxy in
                    ScrollView {
                        LazyVStack(spacing: 0) {
                            ForEach(Array(c.messages.enumerated()), id: \.element.id) { i, m in
                                Turn(message: m, before: i > 0 ? c.messages[i - 1] : nil, after: i + 1 < c.messages.count ? c.messages[i + 1] : nil).id(m.id)
                            }
                            // What is scrolled to: below the last message's time, not only its words.
                            Color.clear.frame(height: Space.edge).id(Self.end)
                        }
                        .padding(.top, Space.edge)
                        .padding(.leading, Space.edge)
                        .padding(.trailing, edge)
                    }
                    .defaultScrollAnchor(.bottom)
                    .onChange(of: c.messages.count, initial: true) { proxy.scrollTo(Self.end, anchor: .bottom) }
                }
                Hairline()
                Composer(conversation: c, title: title(c)).id(c.id)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
        } else {
            Blank("Choose a conversation", "message")
        }
    }
}

struct Composer: View {
    let conversation: Conversation, title: String
    private let model = Model.shared
    @Environment(\.pageEdge) private var edge
    @State private var isTarget = false

    /// Kept outside, so that it is still there after a look at another page.
    private var draft: Binding<Draft> { Binding(get: { model.drafts[conversation.id] ?? Draft() }, set: { model.drafts[conversation.id] = $0.isEmpty && $0.text.isEmpty ? nil : $0 }) }

    var body: some View {
        VStack(alignment: .leading, spacing: Space.gap) {
            if let p = draft.wrappedValue.picture, let i = NSImage(data: p) {
                HStack(alignment: .top, spacing: Space.half) {
                    Image(nsImage: i).resizable().scaledToFit().frame(maxWidth: 160, maxHeight: 96).clipShape(.rect(cornerRadius: 8)).accessibilityLabel("Picture to send")
                    SymbolButton("Remove Picture", "xmark") { draft.wrappedValue.picture = nil }
                }
            }
            HStack(alignment: .bottom, spacing: Space.gap) {
                SymbolButton("Add Picture", "photo") { choose() }
                Field("Message", text: draft.text, lines: 6, submit: send)
                Button("Send", action: send).buttonStyle(.solid).disabled(draft.wrappedValue.isEmpty || !model.isConnected).help(model.isConnected ? "Send" : "The phone is not reachable. What you wrote stays here")
            }
        }
        .padding(.vertical, Space.inside)
        .padding(.leading, Space.gap)
        .padding(.trailing, edge)
        .background(isTarget ? Ink.inset : Ink.surface)
        .dropDestination(for: Data.self) { all, _ in
            guard let p = all.lazy.compactMap(Self.jpeg).first else { return false }
            draft.wrappedValue.picture = p
            return true
        } isTargeted: { isTarget = $0 }
    }

    private func choose() {
        let p = NSOpenPanel()
        p.allowedContentTypes = [.image]
        if p.runModal() == .OK, let u = p.url, let d = try? Data(contentsOf: u) { draft.wrappedValue.picture = Self.jpeg(d) }
    }

    /// The network of a phone carries about a megabyte; the phone shrinks it to what it allows.
    static func jpeg(_ d: Data) -> Data? {
        guard let i = Still.read(d) else { return nil }
        let f = min(1, 2048 / CGFloat(max(i.width, i.height)))
        let w = Int(CGFloat(i.width) * f), h = Int(CGFloat(i.height) * f)
        guard let c = CGContext(data: nil, width: w, height: h, bitsPerComponent: 8, bytesPerRow: 0, space: CGColorSpace(name: CGColorSpace.sRGB)!, bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue) else { return nil }
        // Pictures without a background would turn black.
        c.setFillColor(.white)
        c.fill(CGRect(x: 0, y: 0, width: w, height: h))
        c.interpolationQuality = .high
        c.draw(i, in: CGRect(x: 0, y: 0, width: w, height: h))
        return c.makeImage().flatMap { NSBitmapImageRep(cgImage: $0).representation(using: .jpeg, properties: [.compressionFactor: 0.85]) }
    }

    private func send() {
        let d = draft.wrappedValue
        guard !d.isEmpty, model.isConnected else { return }
        model.sendText(d.text.trimmingCharacters(in: .whitespacesAndNewlines), to: conversation.numbers, sim: conversation.last?.sim, picture: d.picture)
        model.drafts[conversation.id] = nil
    }
}

/// One message in its turn: close to the ones of the same person, a clear step to the other's, the
/// time once at the end.
private struct Turn: View {
    let message: WireSms, before: WireSms?, after: WireSms?

    private func isOneTurn(_ a: WireSms, _ b: WireSms) -> Bool { a.outgoing == b.outgoing && b.whenMs < a.whenMs + 180_000 }
    private func day(_ m: WireSms) -> Date { Calendar.current.startOfDay(for: Date(timeIntervalSince1970: Double(m.whenMs) / 1000)) }

    var body: some View {
        let side: Alignment = message.outgoing ? .trailing : .leading
        VStack(alignment: message.outgoing ? .trailing : .leading, spacing: Space.half) {
            if before.map({ day($0) != day(message) }) ?? true {
                Text(Calendar.current.isDateInToday(day(message)) ? "Today" : day(message).formatted(.dateTime.weekday(.abbreviated).day().month(.abbreviated)))
                    .font(.meta).foregroundStyle(Ink.soft).frame(maxWidth: .infinity).padding(.vertical, Space.gap)
            }
            ForEach(message.pictures.indices, id: \.self) { i in
                if let p = NSImage(data: message.pictures[i]) {
                    Image(nsImage: p).resizable().scaledToFit().frame(maxWidth: 240, maxHeight: 240)
                        .clipShape(.rect(cornerRadius: 16, style: .continuous))
                        .accessibilityLabel("Picture")
                        .contextMenu {
                            Button("Copy") {
                                NSPasteboard.general.clearContents()
                                NSPasteboard.general.writeObjects([p])
                            }
                        }
                        .draggable(Image(nsImage: p))
                }
            }
            if !message.body.isEmpty {
                Text(message.body)
                    .textSelection(.enabled)
                    .padding(.horizontal, Space.inside)
                    .padding(.vertical, Space.gap)
                    .foregroundStyle(message.outgoing ? Ink.onInk : Ink.ink)
                    .background(message.outgoing ? Ink.ink : Ink.module, in: .rect(cornerRadius: 16, style: .continuous))
            }
            if message.state == .failed {
                Text("Not sent").font(.label).foregroundStyle(Ink.signalText).padding(.horizontal, Space.inside)
            } else if after.map({ !isOneTurn(message, $0) }) ?? true {
                Text(clock).font(.meta).foregroundStyle(Ink.soft).padding(.horizontal, message.body.isEmpty ? 0 : Space.inside)
            }
        }
        .frame(maxWidth: 400, alignment: side)
        .frame(maxWidth: .infinity, alignment: side)
        .padding(.top, before == nil ? 0 : before.map { isOneTurn($0, message) } == true ? Space.half : Space.edge)
    }

    private var clock: String { Date(timeIntervalSince1970: Double(message.whenMs) / 1000).formatted(date: .omitted, time: .shortened) }
}

private struct NewMessage: View {
    @Environment(\.dismiss) private var dismiss
    @State private var to = ""
    @State private var text = ""
    private let model = Model.shared

    private var matches: [(WireContact, String)] {
        guard to.count > 1, to.filter(\.isNumber).count < 3 else { return [] }
        return model.contacts.filter { $0.name.localizedCaseInsensitiveContains(to) }.prefix(4).flatMap { c in c.numbers.map { (c, $0) } }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: Space.inside) {
            Text("New Message").font(.display)
            Field("Name or number", text: $to)
            ForEach(matches, id: \.1) { c, n in
                Button { to = n } label: {
                    HStack(spacing: Space.inside) {
                        Face(number: n, size: 24)
                        Text(c.name).font(.name)
                        Spacer()
                        Text(n).font(.meta).foregroundStyle(Ink.soft)
                    }
                    .padding(.horizontal, Space.gap)
                    .frame(minHeight: 36)
                }
                .buttonStyle(Press(look: .bare, radius: 8))
            }
            Field("Message", text: $text, lines: 8)
            HStack(spacing: Space.gap) {
                Button { dismiss() } label: { Text("Cancel").frame(maxWidth: .infinity) }.buttonStyle(.quiet).keyboardShortcut(.cancelAction)
                Button { model.sendText(text, to: [to], sim: nil); dismiss() } label: { Text("Send").frame(maxWidth: .infinity) }
                    .buttonStyle(.solid).keyboardShortcut(.defaultAction)
                    .disabled(text.isEmpty || to.filter(\.isNumber).count < 3 || !model.isConnected)
            }
        }
        .padding(Space.page)
        .frame(width: 420)
        .paper()
    }
}

// MARK: - Calls

struct CallsPage: View {
    private let model = Model.shared
    @Environment(\.pageEdge) private var edge
    @State private var search = ""
    @State private var number = ""
    /// Only where both do not fit beside each other.
    @State private var showsKeys = false

    var body: some View {
        GeometryReader { g in
            let isWide = g.size.width >= 620
            VStack(spacing: 0) {
                PageHeader("Calls") {
                    if isWide || !showsKeys { Field("Search", text: $search, symbol: "magnifyingglass").frame(maxWidth: 200) }
                    if !isWide { SymbolButton(showsKeys ? "Recent Calls" : "Keypad", showsKeys ? "clock" : "square.grid.3x3") { showsKeys.toggle() }.flush() }
                }
                HStack(spacing: 0) {
                    if isWide || !showsKeys { recent }
                    if isWide { Rectangle().fill(Ink.line).frame(width: 1).accessibilityHidden(true) }
                    if isWide || showsKeys {
                        Keypad(number: $number, height: g.size.height - 56).frame(width: isWide ? 304 : nil).frame(maxWidth: isWide ? nil : .infinity)
                    }
                }
                .frame(maxHeight: .infinity)
            }
        }
    }

    @ViewBuilder private var recent: some View {
        let people = search.count < 2 ? [] : Array(model.contacts.filter { $0.name.localizedCaseInsensitiveContains(search) || $0.numbers.contains { $0.contains(search) } }.prefix(8))
        let calls = search.isEmpty ? model.calls : model.calls.filter { ($0.name.isEmpty ? model.name($0.number) : $0.name).localizedCaseInsensitiveContains(search) || $0.number.contains(search) }
        if model.calls.isEmpty && search.isEmpty {
            Blank("No calls yet", "phone", model.isConnected ? "Calls made and received on the phone appear here." : "The phone's calls appear here once it is connected.")
        } else {
            ScrollView {
                LazyVStack(spacing: 0) {
                    if let c = model.call, c.state == .active { now(c); Hairline() }
                    ForEach(people, id: \.id) { c in
                        ForEach(c.numbers, id: \.self) { n in row(c.name, n, n); Hairline() }
                    }
                    ForEach(Array(calls.enumerated()), id: \.offset) { _, e in
                        row(e.name.isEmpty ? model.name(e.number) : e.name, detail(e), e.number, when(e.whenMs), missed: e.missed)
                        Hairline()
                    }
                    if people.isEmpty && calls.isEmpty { Text("Nobody by that name").foregroundStyle(Ink.soft).padding(Space.page) }
                }
                .padding(.horizontal, edge)
            }
            .frame(maxWidth: .infinity)
        }
    }

    /// A call taken on the phone is not in the notch. From here it still comes to the Mac, or ends.
    private func now(_ c: WireCall) -> some View {
        Line(c.name.isEmpty ? (c.number.isEmpty ? "Unknown Number" : model.name(c.number)) : c.name) { Face(number: c.number) } more: {
            Text(model.speakingHere ? "Talking on this Mac" : "Talking on the phone").lineLimit(1)
        } end: {
            if model.canSpeakHere(c) { SymbolButton("Use Mac", "laptopcomputer") { model.command(.speakOnMac) } }
            SymbolButton("End", "phone.down.fill", .critical) { model.command(.hangUp) }.flush()
        }
        .frame(minHeight: 60)
    }

    private func detail(_ e: WireCallLogEntry) -> String {
        if e.missed { return "Missed" }
        let length = e.seconds == 0 ? "" : ", " + Duration.seconds(Int(e.seconds)).formatted(.units(allowed: [.hours, .minutes, .seconds], width: .abbreviated, maximumUnitCount: 1))
        return (e.outgoing ? "Outgoing" : "Incoming") + length
    }

    private func row(_ name: String, _ detail: String, _ number: String, _ time: String? = nil, missed: Bool = false) -> some View {
        Line(name, time) { Face(number: number) } more: {
            Text(detail).foregroundStyle(missed ? Ink.signalText : Ink.soft).lineLimit(1)
        } end: {
            SymbolButton("Call \(name)", "phone") { model.dial(number) }.disabled(!model.isConnected).flush()
        }
        .frame(minHeight: 60)
    }
}

/// Three by four, as on every phone since push buttons. Also takes the Mac's own digit keys.
struct Keypad: View {
    @Binding var number: String
    /// What the page has; the keys share it.
    let height: CGFloat
    private let model = Model.shared
    @Environment(\.pageEdge) private var edge
    @FocusState private var isFocused: Bool
    private static let plan = Plan(["123", "456", "789", "*0#"])
    private static let letters: [Character: String] = ["2": "ABC", "3": "DEF", "4": "GHI", "5": "JKL", "6": "MNO", "7": "PQRS", "8": "TUV", "9": "WXYZ", "0": "+"]

    var body: some View {
        // Number, keys, button and note, with the gaps between them.
        let key = min(max(((height - 206) / 4).rounded(.down), 44), 88)
        VStack(spacing: Space.inside) {
            HStack(spacing: Space.half) {
                Group {
                    if number.isEmpty { Text("Number").font(.words).foregroundStyle(Ink.soft) } else { Readout(text: number, size: 26).textSelection(.enabled) }
                }
                .frame(maxWidth: .infinity)
                if !number.isEmpty { SymbolButton("Delete", "delete.left") { number.removeLast() } }
            }
            .frame(height: 44)
            Modules(plans: [Self.plan], height: key) {
                ForEach(Array("123456789*0#"), id: \.self) { c in
                    Button { number.append(c) } label: {
                        VStack(spacing: 0) {
                            Text(String(c)).font(.custom("SpaceGrotesk-Bold", fixedSize: 20))
                            if key >= 56, let l = Self.letters[c] { Text(l).font(.meta).foregroundStyle(Ink.soft) }
                        }
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                    }
                    .buttonStyle(ModuleStyle())
                    .accessibilityLabel(String(c))
                    .place(c)
                    .measured("key \(c)")
                }
            }
            Button { model.dial(number) } label: { Label("Call", systemImage: "phone.fill").frame(maxWidth: .infinity, minHeight: 44) }
                .buttonStyle(Press(look: .solid, radius: 16))
                .font(.name)
                .disabled(number.filter(\.isNumber).count < 3 || !model.isConnected)
            note
        }
        .padding(edge)
        .marksItself()
        .frame(maxHeight: .infinity, alignment: .top)
        .focusable(interactions: .edit)
        .focused($isFocused)
        .focusEffectDisabled()
        .onKeyPress(characters: CharacterSet(charactersIn: "0123456789*#+")) { k in
            number += k.characters
            return .handled
        }
        .onKeyPress(.delete) { if !number.isEmpty { number.removeLast() }; return .handled }
        .onKeyPress(.return) { if number.filter(\.isNumber).count >= 3 { model.dial(number) }; return .handled }
        .onPasteCommand(of: [.plainText]) { all in
            _ = all.first?.loadObject(ofClass: String.self) { s, _ in
                let digits = (s ?? "").filter { $0.isASCII && ($0.isNumber || "+*#".contains($0)) }
                DispatchQueue.main.async { number = String(digits.prefix(20)) }
            }
        }
        .onAppear { isFocused = true }
    }

    @ViewBuilder private var note: some View {
        if model.usesHeadset {
            Text("You talk through this Mac.").font(.label).foregroundStyle(Ink.soft).frame(minHeight: 32)
        } else if model.extras?.trusted == false && model.isConnected {
            Button { Windows.showSetup() } label: { Text("You talk on the phone. Set up to talk here").font(.label).lineLimit(2).frame(maxWidth: .infinity, minHeight: 32) }
                .buttonStyle(Press(look: .bare, radius: 8))
        } else {
            Text(model.extras?.calls == true ? "You talk through this Mac." : "You talk on the phone.").font(.label).foregroundStyle(Ink.soft).frame(minHeight: 32)
        }
    }
}

// MARK: - Notifications and clipboard

/// Rows whose modules are all as high as the highest among them, and the last row is as full as the others.
struct EvenRows: Layout {
    var narrowest: CGFloat = 300

    private func frames(_ width: CGFloat, _ subviews: Subviews) -> [CGRect] {
        let per = max(Int((width + Space.gap) / (narrowest + Space.gap)), 1)
        var all: [CGRect] = [], y: CGFloat = 0, i = 0
        while i < subviews.count {
            let n = min(per, subviews.count - i), w = (width - Space.gap * CGFloat(n - 1)) / CGFloat(n)
            let h = subviews[i..<(i + n)].map { $0.sizeThatFits(ProposedViewSize(width: w, height: nil)).height }.max() ?? 0
            for k in 0..<n { all.append(CGRect(x: (w + Space.gap) * CGFloat(k), y: y, width: w, height: h.rounded(.up))) }
            y += h.rounded(.up) + Space.gap
            i += n
        }
        return all
    }

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let w = proposal.width.map { $0.isFinite ? $0 : narrowest } ?? narrowest
        return CGSize(width: w, height: frames(w, subviews).last?.maxY ?? 0)
    }

    func placeSubviews(in b: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        for (s, f) in zip(subviews, frames(b.width, subviews)) { s.place(at: CGPoint(x: b.minX + f.minX, y: b.minY + f.minY), proposal: ProposedViewSize(f.size)) }
    }
}

private struct NotificationsPage: View {
    private let model = Model.shared
    @Environment(\.pageEdge) private var edge

    var body: some View {
        VStack(spacing: 0) {
            PageHeader("Notifications", count: model.notifications.count) {
                if !model.notifications.isEmpty {
                    Button("Clear All") { model.clearLatest() }.buttonStyle(.quiet).disabled(!model.notifications.contains { !$0.ongoing })
                }
            }
            if model.notifications.isEmpty {
                Blank("Nothing new", "bell", "What arrives on the phone appears here and in Notification Center.")
            } else {
                ScrollView {
                    LazyVStack(spacing: 0) {
                        ForEach(Array(model.notifications.enumerated()), id: \.element.key) { i, n in
                            if i > 0 { Hairline() }
                            NotificationRow(note: n).padding(.vertical, Space.edge)
                        }
                    }
                    .padding(.horizontal, edge)
                }
            }
        }
    }
}

private struct NotificationRow: View {
    let note: WireNotification
    private let model = Model.shared
    @State private var reply = ""
    @State private var replying: Int?

    var body: some View {
        Line(note.title.isEmpty ? note.appName : note.title, when(note.whenMs), align: .top) { AppIcon(app: note.app) } more: {
            Text(note.brief.map { $0.isEmpty ? note.appName : "\(note.appName), \($0)" } ?? note.appName).lineLimit(1)
            if !note.text.isEmpty { Text(note.text).foregroundStyle(Ink.ink).lineLimit(6).textSelection(.enabled).fixedSize(horizontal: false, vertical: true).frame(maxWidth: 560, alignment: .leading).padding(.top, Space.half) }
            if let p = note.progress { Segments(value: Double(p) / 100).frame(maxWidth: 560).padding(.top, Space.gap).accessibilityElement().accessibilityLabel("Progress, \(p) percent") }
            if note.code != nil || !note.actions.isEmpty {
                // Next to each other if they fit, otherwise below each other.
                ViewThatFits(in: .horizontal) {
                    HStack(spacing: Space.gap) { buttons }
                    VStack(alignment: .leading, spacing: Space.gap) { buttons }
                }
                .padding(.top, Space.gap)
            }
            if let i = replying {
                HStack(spacing: Space.gap) {
                    Field("Reply", text: $reply) { send(i) }
                    Button("Send") { send(i) }.buttonStyle(.solid).disabled(reply.isEmpty)
                }
                .frame(maxWidth: 560)
                .padding(.top, Space.gap)
                .onExitCommand { replying = nil }
            }
        } end: {
            // Takes its room also where nothing can be dismissed, so that all times end on one line.
            SymbolButton("Dismiss", "xmark") { model.dismiss(note) }.frame(height: 16).flush()
                .opacity(note.ongoing ? 0 : 1).disabled(note.ongoing).accessibilityHidden(note.ongoing)
        }
        .contextMenu {
            Button("Open and Show Phone") { model.openOnPhone(note.key) }.disabled(!model.isConnected)
            Button("Dismiss") { model.dismiss(note) }
            Button("Turn Off for \(note.appName)") { Notifier.shared.muted.insert(note.app) }
        }
    }

    @ViewBuilder private var buttons: some View {
        if let c = note.code { Button("Copy \(c)") { model.clipboard.copy(ClipItem(text: c, image: nil, fromPhone: true)) }.buttonStyle(.solid).fixedSize() }
        ForEach(Array(note.actions.prefix(3).enumerated()), id: \.offset) { i, a in
            Button(a.title) { if a.reply { replying = i } else { model.act(note.key, action: i) } }.buttonStyle(.quiet).lineLimit(1).fixedSize()
        }
    }

    private func send(_ i: Int) {
        guard !reply.isEmpty else { return }
        model.act(note.key, action: i, reply: reply)
        (reply, replying) = ("", nil)
    }
}

private struct ClipboardPage: View {
    private let model = Model.shared
    @Environment(\.pageEdge) private var edge
    @State private var search = ""

    var body: some View {
        let found = model.clips.filter { search.isEmpty || $0.text?.localizedCaseInsensitiveContains(search) == true }
        VStack(spacing: 0) {
            PageHeader("Clipboard", count: model.clips.count) {
                if !model.clips.isEmpty {
                    Field("Search", text: $search, symbol: "magnifyingglass").frame(maxWidth: 200)
                    Button("Clear") { model.clearClips() }.buttonStyle(.quiet)
                }
            }
            if found.isEmpty {
                Blank(search.isEmpty ? "Nothing copied yet" : "Nothing found", "clipboard", search.isEmpty ? "What you copy on either device shows up here until you quit. Passwords from password managers are never kept." : "No text you copied contains \(search).")
            } else {
                ScrollView {
                    LazyVStack(spacing: 0) {
                        ForEach(Array(found.enumerated()), id: \.element.id) { i, c in
                            if i > 0 { Hairline() }
                            row(c).padding(.vertical, Space.edge)
                        }
                    }
                    .padding(.horizontal, edge)
                }
            }
        }
    }

    private func row(_ c: ClipItem) -> some View {
        HStack(alignment: .top, spacing: Space.inside) {
            Sign(c.fromPhone ? "smartphone" : "laptopcomputer")
            VStack(alignment: .leading, spacing: 2) {
                Text(c.fromPhone ? "From the phone" : "From this Mac").foregroundStyle(Ink.soft).lineLimit(1)
                if let t = c.text { Text(t).lineLimit(4).fixedSize(horizontal: false, vertical: true).frame(maxWidth: 560, alignment: .leading) } else if let d = c.image, let i = NSImage(data: d) {
                    Image(nsImage: i).resizable().scaledToFit().frame(maxHeight: 120).clipShape(.rect(cornerRadius: 8)).padding(.top, 2)
                }
                HStack(spacing: Space.gap) {
                    Button("Copy") { model.clipboard.copy(c) }.buttonStyle(.quiet)
                    if let t = c.text, let u = URL(string: t), u.scheme == "https" || u.scheme == "http" {
                        Button("Open on Phone") { model.send(WireLink(url: t)) }.buttonStyle(.quiet).disabled(!model.isConnected)
                    }
                }
                .padding(.top, Space.gap)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }
}
