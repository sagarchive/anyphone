// mac/Sources/AnyPhone/AppsPage.swift
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
import SwiftUI

/// The phone's apps; each opens in a window of its own.
struct AppsPage: View {
    private let model = Model.shared
    @Environment(\.pageEdge) private var edge
    @State private var search = ""

    private var apps: [WireApp] {
        search.isEmpty ? model.apps : model.apps.filter { $0.name.localizedCaseInsensitiveContains(search) }
    }

    var body: some View {
        VStack(spacing: 0) {
            PageHeader("Apps", count: model.apps.count) {
                if !model.apps.isEmpty { Field("Search", text: $search, symbol: "magnifyingglass").frame(maxWidth: 200) }
            }
            if model.extras?.panes != true {
                Blank("Apps in windows of their own", "square.grid.2x2", reason) {
                    if model.isConnected && (model.extras?.android ?? 0) >= 34 && model.extras?.trusted == false {
                        Button("Set Up More…") { Windows.showSetup() }.buttonStyle(.solid)
                    }
                }
            } else if apps.isEmpty {
                Blank(model.apps.isEmpty ? "Asking the phone for its apps" : "Nothing found", "square.grid.2x2")
            } else {
                GeometryReader { g in
                    ScrollView {
                        // By all there are, so that the columns stay while searching.
                        LazyVGrid(columns: columns(model.apps.count, g.size.width - edge * 2, least: 96), spacing: Space.gap) {
                            ForEach(apps, id: \.id) { cell($0) }
                        }
                        .padding(edge)
                    }
                }
            }
        }
        .onChange(of: model.extras?.panes, initial: true) { _, on in if on == true { model.send(WireAppsWanted()) } }
    }

    private var reason: String {
        guard model.isConnected else { return "Shown once the phone is connected." }
        guard let e = model.extras else { return "Asking the phone whether it can do this." }
        if e.android < 34 { return "Needs Android 14 or later on the phone." }
        if e.trusted { return "Starting on the phone. Both devices have to be on the same Wi-Fi for this." }
        return "They keep working while the phone is locked. Needs a setup of about two minutes, once."
    }

    private func cell(_ a: WireApp) -> some View {
        Button { model.open(a) } label: {
            VStack(spacing: Space.gap) {
                AppIcon(app: a.id, size: 40)
                Text(a.name).font(.label).lineLimit(1)
            }
            .padding(.horizontal, Space.half)
            .frame(maxWidth: .infinity, minHeight: 96)
        }
        .buttonStyle(ModuleStyle())
        .help(a.name)
    }
}
