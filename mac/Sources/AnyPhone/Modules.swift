// mac/Sources/AnyPhone/Modules.swift
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
import SwiftUI

/// Where the modules of a page lie, written as it looks: each letter takes all the cells it stands in.
struct Plan: Equatable {
    struct Place: Equatable { var x: Int, y: Int, w: Int, h: Int }

    let columns: Int, rows: Int
    let places: [Character: Place]

    init(_ lines: [String]) {
        columns = lines.first?.count ?? 0
        rows = lines.count
        var all: [Character: Place] = [:]
        for (y, line) in lines.enumerated() {
            for (x, c) in line.enumerated() {
                guard let p = all[c] else { all[c] = Place(x: x, y: y, w: 1, h: 1); continue }
                all[c] = Place(x: p.x, y: p.y, w: max(p.w, x - p.x + 1), h: max(p.h, y - p.y + 1))
            }
        }
        places = all
    }

    /// Nothing overlaps and no cell is empty.
    var isFull: Bool {
        var seen = Set<Int>()
        for p in places.values {
            for y in p.y..<(p.y + p.h) { for x in p.x..<(p.x + p.w) { if !seen.insert(y * columns + x).inserted { return false } } }
        }
        return seen.count == columns * rows
    }

    /// Rows of equal modules, `wide` cells each. What is left over in the last row is shared out, so
    /// that no row ends early.
    static func rows(_ n: Int, columns: Int, wide: Int) -> Plan {
        let per = max(columns / wide, 1)
        var lines: [String] = [], left = n, i = 0
        while left > 0 {
            let here = min(left, per)
            var line = ""
            for k in 0..<here {
                let width = columns / here + (k >= here - columns % here ? 1 : 0)
                line += String(repeating: letter(i), count: width)
                i += 1
            }
            lines.append(line)
            left -= here
        }
        return Plan(lines)
    }

    /// The letters `rows` gives, in order.
    static func letter(_ i: Int) -> Character { Character(UnicodeScalar(UInt32(0x4E00 + i))!) }

    /// The one an arrow key leads to: the nearest beginning in that direction, the straightest if two are equal.
    func next(from c: Character, _ d: MoveCommandDirection) -> Character? {
        guard let p = places[c] else { return places.min { ($0.value.y, $0.value.x) < ($1.value.y, $1.value.x) }?.key }
        func far(_ q: Place) -> (Int, Int, Int)? {
            let side = d == .left || d == .right
            let away = switch d {
            case .left: p.x - (q.x + q.w)
            case .right: q.x - (p.x + p.w)
            case .up: p.y - (q.y + q.h)
            default: q.y - (p.y + p.h)
            }
            let isBeside = side ? q.y < p.y + p.h && q.y + q.h > p.y : q.x < p.x + p.w && q.x + q.w > p.x
            guard away >= 0, isBeside else { return nil }
            return (away, side ? abs(q.y - p.y) : abs(q.x - p.x), side ? q.y : q.x)
        }
        return places.compactMap { k, q in far(q).map { (k, $0) } }.min { $0.1 < $1.1 }?.0
    }
}

/// Columns for things there can be any number of: as many as have room, or up to two fewer where the
/// last row then ends less early.
func columns(_ n: Int, _ width: CGFloat, least: CGFloat) -> [GridItem] {
    let most = max(Int((width + Space.gap) / (least + Space.gap)), 1)
    func empty(_ c: Int) -> Double { Double((c - n % c) % c) / Double(c) }
    let c = (max(most - 2, min(most, 2))...most).reversed().min { empty($0) < empty($1) } ?? most
    return Array(repeating: GridItem(.flexible(), spacing: Space.gap), count: c)
}

private struct PlaceKey: LayoutValueKey { static let defaultValue: Character = " " }
extension View { func place(_ c: Character) -> some View { layoutValue(key: PlaceKey.self, value: c) } }

/// Lays modules out by the widest plan whose cells are still large enough.
struct Modules: Layout {
    /// Narrow to wide.
    let plans: [Plan]
    /// Rows of this height; otherwise cells are square, within reason.
    var height: CGFloat?
    static let gap = Space.gap

    static func choose(_ plans: [Plan], _ width: CGFloat) -> Plan {
        plans.last { (width - gap * CGFloat($0.columns - 1)) / CGFloat($0.columns) >= Space.cell } ?? plans[0]
    }

    static func cell(_ p: Plan, _ width: CGFloat, _ height: CGFloat?) -> CGSize {
        let w = (width - gap * CGFloat(p.columns - 1)) / CGFloat(p.columns)
        return CGSize(width: w, height: height ?? min(max(w.rounded(), Space.cell), 128))
    }

    static func frame(_ q: Plan.Place, _ cell: CGSize) -> CGRect {
        // Edges on half points, so that every gap is exactly the same.
        func edge(_ i: Int) -> CGFloat { ((cell.width + gap) * CGFloat(i) * 2).rounded() / 2 }
        let x = edge(q.x), y = (cell.height + gap) * CGFloat(q.y)
        return CGRect(x: x, y: y, width: edge(q.x + q.w) - gap - x, height: (cell.height + gap) * CGFloat(q.h) - gap)
    }

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let width = proposal.width.map { $0.isFinite ? $0 : 0 } ?? 0, w = max(width, CGFloat(plans[0].columns) * Space.cell / 2)
        let p = Self.choose(plans, w)
        return CGSize(width: w, height: (Self.cell(p, w, height).height + Self.gap) * CGFloat(p.rows) - Self.gap)
    }

    func placeSubviews(in b: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        let p = Self.choose(plans, b.width), cell = Self.cell(p, b.width, height)
        for s in subviews {
            guard let q = p.places[s[PlaceKey.self]] else { s.place(at: CGPoint(x: -10_000, y: 0), proposal: .zero); continue }
            let f = Self.frame(q, cell)
            s.place(at: CGPoint(x: b.minX + f.minX, y: b.minY + f.minY), proposal: ProposedViewSize(f.size))
        }
    }
}

/// One thing the phone can do, one cell large.
struct ModuleAction: Identifiable {
    let id: Character
    let title: String, symbol: String
    var help: String?
    /// What it does, in a few words that fit below its name.
    var hint: String?
    var isOn = false
    /// Something of the phone is running because of it.
    var isLive = false
    var isEnabled = true
    let act: () -> Void
}

/// Tiles in rows of four, and one way through them for the keyboard: Tab stops here once, the arrow
/// keys walk through the tiles as they lie, Return or Space presses.
struct Board: View {
    let plan: Plan, actions: [ModuleAction]
    var height: CGFloat = 80
    /// Where there is room, each says what it does.
    var showsHints = false
    @FocusState private var isFocused: Bool
    @State private var at: Character?
    @State private var width: CGFloat = 0

    /// If one name needs two lines, all tiles leave room for two, so that symbols stay on one line.
    private var lines: Int {
        let room = Modules.cell(plan, max(width, 300), height).width - ActionModule.edge * 2
        return actions.contains { ActionModule.width($0.title) > room } ? 2 : 1
    }

    var body: some View {
        Modules(plans: [plan], height: height) {
            ForEach(actions) { a in
                ActionModule(action: a, lines: lines, showsHint: showsHints, hasFocus: isFocused && at == a.id).place(a.id).measured("tile \(a.title)")
            }
        }
        .background { GeometryReader { g in Color.clear.onChange(of: g.size.width, initial: true) { width = $1 } } }
        .focusable(interactions: .edit)
        .focused($isFocused)
        .focusEffectDisabled()
        .onMoveCommand { d in at = plan.next(from: at ?? " ", d) ?? at }
        .onKeyPress(keys: [.return, .space]) { _ in
            guard let a = actions.first(where: { $0.id == at }) else { return .ignored }
            if a.isEnabled { a.act() }
            return .handled
        }
        .onChange(of: isFocused) { _, on in at = on ? at ?? actions.first?.id : nil }
    }
}

/// Symbol over name, both in the middle.
struct ActionModule: View {
    let action: ModuleAction
    var lines = 1
    var showsHint = false
    var hasFocus = false
    static let edge: CGFloat = 4

    static func width(_ s: String) -> CGFloat {
        ceil((s as NSString).size(withAttributes: [.font: NSFont(name: "SpaceGrotesk-Regular", size: 12) ?? .systemFont(ofSize: 12)]).width)
    }

    var body: some View {
        Button(action: action.act) {
            VStack(spacing: showsHint ? 4 : 6) {
                Image(systemName: action.symbol).font(.symbol(18)).frame(height: showsHint ? 20 : 22)
                Text(action.title).font(.label).lineLimit(lines).multilineTextAlignment(.center).frame(height: CGFloat(lines) * 16)
                if showsHint, let hint = action.hint {
                    Text(hint).font(.hint).lineLimit(3 - lines).multilineTextAlignment(.center).opacity(0.7).frame(height: CGFloat(3 - lines) * 14, alignment: .top)
                }
            }
            .padding(Self.edge)
            .measured("inside \(action.title)")
            .frame(maxWidth: .infinity, maxHeight: .infinity)
        }
        .buttonStyle(ModuleStyle(isOn: action.isOn, isLive: action.isLive))
        .ring(hasFocus, radius: 16)
        .disabled(!action.isEnabled)
        .help(action.help ?? action.title)
        .accessibilityAddTraits(action.isOn ? .isSelected : [])
        .accessibilityValue(action.isLive ? "Live" : "")
    }
}

/// On: ink and surface change places. Live: signal.
struct ModuleStyle: ButtonStyle {
    var isOn = false
    var isLive = false

    func makeBody(configuration c: Configuration) -> some View { Face(c: c, isOn: isOn, isLive: isLive) }

    private struct Face: View {
        let c: Configuration, isOn: Bool, isLive: Bool
        @Environment(\.isEnabled) private var isEnabled
        @Environment(\.accessibilityReduceMotion) private var still
        @State private var isUnderPointer = false

        var body: some View {
            let further = (isUnderPointer || c.isPressed) && isEnabled
            c.label
                .foregroundStyle(isLive ? .white : isOn ? Ink.onInk : Ink.ink)
                .background(isLive ? Ink.signal.opacity(further ? 0.85 : 1) : isOn ? Ink.ink.opacity(further ? 0.85 : 1) : further ? Ink.inset : Ink.module, in: .rect(cornerRadius: 16, style: .continuous))
                .contentShape(.rect(cornerRadius: 16, style: .continuous))
                .scaleEffect(c.isPressed && !still ? 0.97 : 1)
                .animation(c.isPressed ? Motion.press : Motion.touch, value: c.isPressed)
                .opacity(isEnabled ? 1 : 0.5)
                .onHover { isUnderPointer = $0 }
                .focusEffectDisabled()
        }
    }
}

extension View {
    /// The ground every module stands on.
    func module(_ fill: Color = Ink.module, padding: CGFloat = Space.edge) -> some View {
        self.padding(padding)
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
            .background(fill, in: .rect(cornerRadius: 16, style: .continuous))
    }

    /// For the test that measures the grid; nothing in the app itself.
    @ViewBuilder func measured(_ id: String) -> some View {
        #if SELFTEST
        background { GeometryReader { g in Color.clear.onChange(of: g.frame(in: .global), initial: true) { Measured.frames[id] = $1 } } }
        #else
        self
        #endif
    }
}

#if SELFTEST
@MainActor enum Measured { static var frames: [String: CGRect] = [:] }
#endif
