// mac/Sources/AnyPhone/Browse.swift
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
import SwiftUI

/// Small pictures of the phone's files, asked for one screenful at a time.
@MainActor @Observable
final class Thumbs {
    static let shared = Thumbs()
    private(set) var images: [String: NSImage] = [:]
    @ObservationIgnored private var asked: Set<String> = []

    func phoneGone() { (images, asked) = ([:], []) }

    func want(_ path: String, pixels: UInt32) {
        guard asked.insert(path).inserted else { return }
        Model.shared.ask { WireThumbnailWanted(request: $0, path: path, pixels: pixels) } then: { r in
            if let t = r as? WireThumbnail, let i = NSImage(data: t.jpeg) { self.images[path] = i }
        }
    }
}

struct PhotosPage: View {
    private let model = Model.shared
    @Environment(\.pageEdge) private var edge
    private let thumbs = Thumbs.shared
    @State private var photos: [WireEntry] = []
    @State private var error: String?
    @State private var chosen: Set<String> = []
    @State private var loading = false

    var body: some View {
        VStack(spacing: 0) {
            PageHeader("Photos", count: photos.count) {
                if !chosen.isEmpty { Button("Clear") { chosen = [] }.buttonStyle(.quiet) }
                Button(chosen.isEmpty ? "Copy to Downloads" : "Copy \(chosen.count) to Downloads") {
                    chosen.forEach { model.send(WireFetch(path: $0)) }
                    chosen = []
                }
                .buttonStyle(.solid)
                .disabled(chosen.isEmpty)
                .help(chosen.isEmpty ? "Choose photos first" : "Copy to Downloads")
                SymbolButton("Reload", "arrow.clockwise", action: load).disabled(!model.isConnected).flush()
            }
            if photos.isEmpty {
                if !model.isConnected { Blank("Photos", "photo", "The phone's photos appear here once it is connected.") }
                else if let error { Blank("Photos are not available", "photo", error) { Button("Try Again", action: load).buttonStyle(.solid) } }
                else { Blank(loading ? "Asking the phone for its photos" : "No photos", "photo", loading ? nil : "Photos and videos taken with the phone appear here.") }
            } else {
                GeometryReader { g in
                    ScrollView {
                        LazyVGrid(columns: columns(photos.count, g.size.width - edge * 2, least: 128), spacing: Space.gap) {
                            ForEach(photos, id: \.name) { p in
                                cell(p).onAppear { thumbs.want(p.name, pixels: 480) }
                            }
                        }
                        .padding(edge)
                    }
                }
            }
        }
        .onAppear(perform: load)
        .onChange(of: model.isConnected) { _, on in if on { load() } }
    }

    private func load() {
        loading = true
        model.ask { WireListWanted(request: $0, path: "photos:") } then: { r in
            guard let l = r as? WireListing else { return }
            (photos, error, loading) = (l.entries, l.error, false)
        }
    }

    private func cell(_ p: WireEntry) -> some View {
        let on = chosen.contains(p.name), video = [".mp4", ".mkv", ".webm", ".3gp", ".mov"].contains { p.name.lowercased().hasSuffix($0) }
        return Button { if on { chosen.remove(p.name) } else { chosen.insert(p.name) } } label: {
            Color.clear
                .aspectRatio(1, contentMode: .fit)
                .overlay { if let i = thumbs.images[p.name] { Image(nsImage: i).resizable().scaledToFill() } else { Ink.inset } }
                .overlay(alignment: .bottomLeading) { if video { Image(systemName: "play.fill").font(.symbol(10)).foregroundStyle(.white).frame(width: 24, height: 24).background(.black, in: .circle).padding(6) } }
                .clipShape(.rect(cornerRadius: 8, style: .continuous))
                .overlay(alignment: .topTrailing) {
                    if on { Image(systemName: "checkmark").font(.symbol(11)).foregroundStyle(Ink.onInk).frame(width: 24, height: 24).background(Ink.ink, in: .circle).padding(6) }
                }
                .overlay { if on { RoundedRectangle(cornerRadius: 8, style: .continuous).strokeBorder(Ink.ink, lineWidth: 3) } }
                .contentShape(.rect)
        }
        .buttonStyle(Bare())
        .accessibilityLabel("\(video ? "Video" : "Photo"), \(when(p.modifiedMs))")
        .accessibilityAddTraits(on ? .isSelected : [])
    }
}

struct FilesPage: View {
    private let model = Model.shared
    @Environment(\.pageEdge) private var edge
    @State private var path: [String] = []
    @State private var entries: [WireEntry] = []
    @State private var error: String?
    @State private var chosen: Set<String> = []
    @State private var deleting: [String] = []
    @State private var isLoading = false
    @FocusState private var isFocused: Bool

    private var here: String { path.joined(separator: "/") }
    private func full(_ name: String) -> String { path.isEmpty ? name : here + "/" + name }

    var body: some View {
        VStack(spacing: 0) {
            PageHeader(path.last ?? "Files") {
                if !files(chosen).isEmpty { Button("Copy \(files(chosen).count) to Downloads") { fetch(chosen) }.buttonStyle(.solid) }
                SymbolButton("Reload", "arrow.clockwise", action: load).disabled(!model.isConnected).flush()
            }
            if entries.isEmpty && !model.isConnected {
                Blank("Files", "folder", "The phone's files appear here once it is connected.")
            } else if let error {
                trail
                Blank("This folder is not available", "folder", error) { Button("Try Again", action: load).buttonStyle(.solid) }
            } else if entries.isEmpty {
                trail
                Blank(isLoading ? "Opening" : "This folder is empty", "folder")
            } else {
                trail
                ScrollViewReader { proxy in
                    ScrollView {
                        LazyVStack(spacing: 0) { ForEach(entries) { row($0).id($0.name); Hairline().padding(.horizontal, Space.gap) } }.padding(.horizontal, edge - Space.gap)
                    }
                    .focusable(interactions: .edit)
                    .focused($isFocused)
                    .focusEffectDisabled()
                    .onMoveCommand { d in
                        guard d == .up || d == .down else { return }
                        let i = entries.firstIndex { chosen.contains($0.name) } ?? -1, to = min(max(i + (d == .down ? 1 : -1), 0), entries.count - 1)
                        chosen = [entries[to].name]
                        proxy.scrollTo(entries[to].name)
                    }
                    .onKeyPress(.return) { chosen.forEach(open); return .handled }
                }
            }
        }
        .confirmationDialog(deleting.count == 1 ? "Delete \(deleting[0]) from the phone?" : "Delete \(deleting.count) files from the phone?", isPresented: Binding(get: { !deleting.isEmpty }, set: { if !$0 { deleting = [] } })) {
            Button("Delete", role: .destructive) {
                deleting.forEach { model.send(WireRemove(path: full($0))) }
                deleting = []
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.5, execute: load)
            }
        } message: {
            Text("This cannot be undone.")
        }
        .onAppear(perform: load)
        .onChange(of: model.isConnected) { _, on in if on { load() } }
    }

    private func files(_ names: Set<String>) -> [String] { names.filter { n in entries.contains { $0.name == n && !$0.folder } } }
    private func fetch(_ names: Set<String>) { files(names).forEach { model.send(WireFetch(path: full($0))) }; chosen = [] }

    /// Where this folder is; each step leads back there.
    private var trail: some View {
        VStack(spacing: 0) {
            HStack(spacing: 0) {
                ForEach(0...path.count, id: \.self) { i in
                    if i > 0 { Text("/").font(.meta).foregroundStyle(Ink.soft) }
                    Button { path = Array(path.prefix(i)); load() } label: { Text(i == 0 ? "Phone" : path[i - 1]).font(i == path.count ? .custom("SpaceGrotesk-Bold", fixedSize: 12) : .label).lineLimit(1).padding(.horizontal, Space.gap).frame(minHeight: 28) }
                        .buttonStyle(Press(look: .bare, radius: 8)).allowsHitTesting(i != path.count).layoutPriority(i == path.count ? 1 : 0)
                }
                Spacer(minLength: Space.gap)
                Text("Changed").font(.label).foregroundStyle(Ink.soft).frame(width: 80, alignment: .leading).padding(.trailing, Space.gap)
                Text("Size").font(.label).foregroundStyle(Ink.soft).frame(width: 80, alignment: .trailing)
            }
            .padding(.leading, edge - Space.gap)
            .padding(.trailing, edge)
            .frame(height: 35)
            Hairline()
        }
    }

    private func row(_ e: WireEntry) -> some View {
        let on = chosen.contains(e.name)
        return HStack(spacing: Space.gap) {
            Image(systemName: e.folder ? "folder.fill" : "doc").font(.symbol()).frame(width: 24)
            Text(e.name).lineLimit(1).truncationMode(.middle)
            Spacer(minLength: Space.gap)
            Text(when(e.modifiedMs)).font(.meta).foregroundStyle(on ? Ink.onInk : Ink.soft).lineLimit(1).frame(width: 80, alignment: .leading)
            Text(e.folder ? "" : e.size.formatted(.byteCount(style: .file))).font(.meta).foregroundStyle(on ? Ink.onInk : Ink.soft).lineLimit(1).frame(width: 80, alignment: .trailing)
        }
        .foregroundStyle(on ? Ink.onInk : Ink.ink)
        .padding(.horizontal, Space.gap)
        .frame(minHeight: 36)
        .background(on ? Ink.ink : .clear, in: .rect(cornerRadius: 8, style: .continuous))
        .ring(isFocused && on, radius: 8)
        .contentShape(.rect)
        .gesture(TapGesture(count: 2).onEnded { open(e.name) })
        .simultaneousGesture(TapGesture().onEnded {
            if NSEvent.modifierFlags.contains(.command) { if on { chosen.remove(e.name) } else { chosen.insert(e.name) } } else { chosen = [e.name] }
        })
        .contextMenu {
            if e.folder { Button("Open") { open(e.name) } } else {
                Button("Copy to Downloads") { fetch(on ? chosen : [e.name]) }
                Button("Delete from Phone") { deleting = on ? files(chosen) : [e.name] }
            }
        }
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(on ? [.isButton, .isSelected] : .isButton)
        .accessibilityAction { open(e.name) }
    }

    private func open(_ name: String) {
        guard let e = entries.first(where: { $0.name == name }) else { return }
        if e.folder { path.append(name); load() } else { model.send(WireFetch(path: full(name))) }
    }

    private func load() {
        (chosen, isLoading) = ([], true)
        let wanted = here
        model.ask { WireListWanted(request: $0, path: wanted) } then: { r in
            guard let l = r as? WireListing, wanted == here else { return }
            (error, isLoading) = (l.error, false)
            entries = l.entries.sorted { ($0.folder ? 0 : 1, $0.name.lowercased()) < ($1.folder ? 0 : 1, $1.name.lowercased()) }
        }
    }
}

extension WireEntry: Identifiable { var id: String { name } }
