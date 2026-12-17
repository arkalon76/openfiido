import Foundation
import FiidoKit
import SwiftUI

struct RegisterRow: Identifiable {
    let id: Int
    let name: String
    let definition: RegisterDefinition?
    let raw: String
    let value: String
    let unit: String
    let badge: BadgeKind?
    let t2: String
    let changedAt: Date?
    let changes: Int
    let isCounter: Bool
    let hasData: Bool
    let nonZero: Bool
}

struct RegistersView: View {
    enum Filter: String, CaseIterable, Identifiable {
        case all = "All", documented = "Documented", undocumented = "Undocumented", changed = "Changed", nonZero = "Non-zero"
        var id: String { rawValue }
    }

    @Environment(FiidoSession.self) private var session
    @Environment(AppModel.self) private var model
    @State private var filter: Filter = .all
    @State private var search = ""
    @State private var selection: Int?
    @State private var showInspector = true

    private var rows: [RegisterRow] {
        let snap = session.snapshot
        let tracker = model.tracker
        var out: [RegisterRow] = []
        for d in session.definition.registers {
            let reg = snap.registers[d.address]
            let e = tracker.entries[d.address]
            let counterQuiet = d.isCounter && !tracker.includeCounters
            out.append(RegisterRow(
                id: d.address, name: d.name, definition: d,
                raw: d.isSensitive ? "<hidden>" : (reg.map { $0.rawDisplay } ?? "–"),
                value: reg?.value.display ?? "–", unit: d.unit ?? "", badge: d.badge,
                t2: d.t2Value.map { $0.display } ?? "", changedAt: counterQuiet ? nil : e?.changedAt, changes: e?.changes ?? 0,
                isCounter: d.isCounter, hasData: reg != nil,
                nonZero: reg?.raw.contains { $0 != 0 } ?? false))
        }
        for (addr, e) in tracker.entries where session.definition.register(covering: addr) == nil {
            out.append(RegisterRow(id: addr, name: "(undocumented)", definition: nil, raw: Hex.string(e.raw), value: "", unit: "", badge: nil,
                                   t2: "", changedAt: e.changedAt, changes: e.changes, isCounter: false, hasData: true, nonZero: e.raw.contains { $0 != 0 }))
        }
        out.sort { $0.id < $1.id }
        let q = search.lowercased()
        return out.filter { r in
            switch filter {
            case .all: break
            case .documented: if r.definition == nil { return false }
            case .undocumented: if r.definition != nil && r.definition?.status != .unknown { return false }
            case .changed: if !tracker.hasChanged(r.id, isCounter: r.isCounter) { return false }
            case .nonZero: if !r.nonZero { return false }
            }
            guard !q.isEmpty else { return true }
            return r.name.lowercased().contains(q) || Hex.address(r.id).lowercased().contains(q) || r.value.lowercased().contains(q) || r.raw.lowercased().contains(q)
        }
    }

    var body: some View {
        let rows = rows
        VStack(spacing: 0) {
            controls
            Divider()
            Table(rows, selection: $selection) {
                TableColumn("Addr") { r in MonoText(Hex.address(r.id), size: 12) }.width(52)
                TableColumn("Name") { r in
                    HStack(spacing: 4) {
                        if r.definition?.isSensitive == true { Image(systemName: "eye.slash").foregroundStyle(.secondary) }
                        Text(r.name).foregroundStyle(r.definition == nil ? .secondary : .primary)
                    }
                }
                .width(min: 120, ideal: 170)
                TableColumn("Raw") { r in FlashText(text: r.raw, changedAt: r.changedAt, dim: !r.hasData) }.width(min: 90, ideal: 140)
                TableColumn("Value") { r in
                    HStack(spacing: 4) {
                        FlashText(text: r.value, changedAt: r.changedAt, mono: false, dim: !r.hasData)
                        if !r.unit.isEmpty { Text(r.unit).font(.caption).foregroundStyle(.secondary) }
                    }
                }
                .width(min: 100, ideal: 170)
                TableColumn("Status") { r in if let b = r.badge { StatusBadge(kind: b) } }.width(84)
                TableColumn("T2 ref") { r in
                    if !r.t2.isEmpty { Text(r.t2).font(.system(size: 11)).foregroundStyle(r.t2 == r.value ? Color.green : Color.secondary) }
                }
                .width(min: 60, ideal: 90)
                TableColumn("Changed") { r in
                    Text(r.changedAt.map(Fmt.clock) ?? "").font(.system(size: 11, design: .monospaced)).foregroundStyle(.secondary)
                }
                .width(66)
                TableColumn("#") { r in
                    Text(r.changes == 0 ? "" : "\(r.changes)").font(.system(size: 11, design: .monospaced)).foregroundStyle(.secondary)
                }
                .width(36)
            }
            .onChange(of: selection) { _, new in if new != nil { showInspector = true } }
        }
        .inspector(isPresented: $showInspector) {
            Group {
                if let a = selection {
                    RegisterInspector(address: a)
                } else {
                    ContentUnavailableView("Select a register", systemImage: "memorychip", description: Text("Bits, history and provenance appear here."))
                }
            }
            .inspectorColumnWidth(min: 300, ideal: 360, max: 480)
        }
        .toolbar {
            ToolbarItem { Button { showInspector.toggle() } label: { Label("Inspector", systemImage: "sidebar.trailing") } }
        }
    }

    private var controls: some View {
        @Bindable var tracker = model.tracker
        return HStack(spacing: 12) {
            Picker("Filter", selection: $filter) {
                ForEach(Filter.allCases) { Text($0.rawValue).tag($0) }
            }
            .pickerStyle(.segmented).frame(width: 420).labelsHidden()
            TextField("Search name, address, value", text: $search).textFieldStyle(.roundedBorder).frame(maxWidth: 230)
            Spacer()
            Toggle("Show counters", isOn: $tracker.includeCounters)
                .help("Counters such as ride_time tick by themselves. Hidden from highlights and the Changed filter by default.")
            Toggle(isOn: Binding(get: { model.watchMode }, set: { model.setWatch($0) })) {
                Label("Watch", systemImage: "eye")
            }
            .toggleStyle(.button)
            .disabled(!session.connectionState.isConnected)
            .help("Continuous full sweep with change highlighting (uses the poller in full-sweep mode)")
            Button { model.sweep() } label: { Label("Sweep", systemImage: "waveform.path.ecg") }
                .disabled(!session.connectionState.isConnected || session.sweepProgress != nil)
            if let p = session.sweepProgress {
                ProgressView(value: p).frame(width: 90)
                Text("\(Int(p * 100)) %").font(.caption.monospacedDigit())
            } else if let s = session.lastSweep {
                Text("last sweep \(Fmt.clock(s.startedAt)) · \(s.duration.shortText) · \(s.undocumented.count) undocumented bytes")
                    .font(.caption).foregroundStyle(.secondary)
            }
        }
        .padding(8)
    }
}

// MARK: - Inspector

struct RegisterInspector: View {
    @Environment(FiidoSession.self) private var session
    @Environment(AppModel.self) private var model
    let address: Int
    @State private var rawHex = ""

    private var def: RegisterDefinition? { session.definition.register(at: address) ?? session.definition.register(covering: address) }
    private var reg: DecodedRegister? { def.flatMap { session.snapshot.registers[$0.address] } }
    private var entry: RegisterTracker.Entry? { model.tracker.entries[def?.address ?? address] }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                header
                if let d = def {
                    valueSection(d)
                    if d.type == .bits || !d.bits.isEmpty { bitsSection(d) } else if let r = reg, !r.raw.isEmpty { byteBits(r.raw) }
                    provenance(d)
                    rawWrite(d)
                } else {
                    Text("Undocumented byte. Value \(entry.map { Hex.string($0.raw) } ?? "–").").font(.callout)
                    if let r = entry?.raw, !r.isEmpty { byteBits(r) }
                }
                historySection
            }
            .padding(14)
        }
        .onChange(of: address) { _, _ in rawHex = "" }
    }

    private var header: some View {
        HStack(alignment: .firstTextBaseline) {
            VStack(alignment: .leading) {
                Text(def?.name ?? "(undocumented)").font(.system(.title3, design: .monospaced).weight(.semibold))
                Text(Hex.address(address)).font(.system(.callout, design: .monospaced)).foregroundStyle(.secondary)
            }
            Spacer()
            if let d = def { StatusBadge(kind: d.badge) }
        }
    }

    private func valueSection(_ d: RegisterDefinition) -> some View {
        GroupBox("Value") {
            Grid(alignment: .leading, horizontalSpacing: 10, verticalSpacing: 4) {
                GridRow { Text("raw").foregroundStyle(.secondary); MonoText(d.isSensitive ? "<hidden>" : (reg.map { $0.rawDisplay } ?? "–")) }
                GridRow { Text("decoded").foregroundStyle(.secondary); Text((reg?.value.display ?? "–") + (d.unit.map { " " + $0 } ?? "")) }
                GridRow { Text("type").foregroundStyle(.secondary); Text("\(d.type.rawValue) · \(d.size) byte(s)" + (d.scale.map { " · scale \($0)" } ?? "") + (d.offset.map { " · add \($0)" } ?? "")).font(.caption) }
                if let r = d.range { GridRow { Text("range").foregroundStyle(.secondary); Text("\(JSONValue.formatDouble(r.lowerBound)) … \(JSONValue.formatDouble(r.upperBound))" + ((reg?.inRange == false) ? "  OUT OF RANGE" : "")).foregroundStyle(reg?.inRange == false ? .red : .primary) } }
                if let t = d.t2Value {
                    GridRow {
                        Text("T2 ref").foregroundStyle(.secondary)
                        HStack {
                            Text(t.display)
                            if let r = reg { Image(systemName: r.value == t ? "checkmark.circle.fill" : "arrow.triangle.2.circlepath").foregroundStyle(r.value == t ? .green : .orange) }
                        }
                    }
                }
                if d.isCounter { GridRow { Text("counter").foregroundStyle(.secondary); Text("ticks by itself") } }
                if let u = session.snapshot.updatedAt[d.address] { GridRow { Text("updated").foregroundStyle(.secondary); Text(Fmt.clockMs(u)).font(.caption) } }
            }
            .font(.callout).padding(4).frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    private func bitsSection(_ d: RegisterDefinition) -> some View {
        let byte = reg?.raw.first
        return GroupBox("Bits") {
            VStack(alignment: .leading, spacing: 3) {
                ForEach((0 ..< 8).reversed(), id: \.self) { b in
                    let def = d.bits.first { $0.bit == b }
                    let set = byte.map { ($0 >> UInt8(b)) & 1 == 1 }
                    HStack(spacing: 8) {
                        Text("\(b)").font(.system(.caption, design: .monospaced)).frame(width: 14)
                        Text(set.map { $0 ? "1" : "0" } ?? "·").font(.system(.body, design: .monospaced).weight(.bold))
                            .foregroundStyle(set == true ? Color.accentColor : .secondary).frame(width: 14)
                        Text(def?.name ?? "—").foregroundStyle(def == nil ? .tertiary : .primary)
                        if d.closedBits.contains(b) { StatusBadge(kind: .closed, text: "closed bit") }
                        Spacer()
                    }
                }
            }
            .padding(4).frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    private func byteBits(_ bytes: [UInt8]) -> some View {
        GroupBox("Bytes") {
            VStack(alignment: .leading, spacing: 2) {
                ForEach(Array(bytes.prefix(8).enumerated()), id: \.offset) { i, b in
                    HStack {
                        Text("+\(i)").font(.caption).foregroundStyle(.secondary).frame(width: 24, alignment: .leading)
                        Text(String(b, radix: 2).leftPad(8)).font(.system(size: 12, design: .monospaced))
                        Text("0x\(Hex.byte(b)) = \(b)").font(.caption).foregroundStyle(.secondary)
                    }
                }
            }
            .padding(4).frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    private func provenance(_ d: RegisterDefinition) -> some View {
        GroupBox("Provenance") {
            VStack(alignment: .leading, spacing: 5) {
                HStack { if let s = d.source { Chip(text: "src \(s)") }; if let c = d.confidence { Chip(text: "conf \(c)") } }
                Text(d.badge.explanation).font(.caption).foregroundStyle(.secondary)
                if let n = d.note { Text(n).font(.callout).fixedSize(horizontal: false, vertical: true) }
                let cmds = session.definition.commands.filter { $0.targetAddress == d.address }
                if !cmds.isEmpty {
                    Text("Commands writing here: " + cmds.map(\.name).joined(separator: ", ")).font(.caption).foregroundStyle(.secondary)
                }
            }
            .padding(4).frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    private var historySection: some View {
        GroupBox("History (\(entry?.history.count ?? 0))") {
            VStack(alignment: .leading, spacing: 2) {
                if let h = entry?.history, !h.isEmpty {
                    ForEach(h.reversed().prefix(40)) { c in
                        HStack(spacing: 8) {
                            Text(Fmt.clockMs(c.date)).font(.system(size: 10, design: .monospaced)).foregroundStyle(.secondary)
                            MonoText(c.raw, size: 11)
                            if !c.display.isEmpty { Text(c.display).font(.caption).foregroundStyle(.secondary).lineLimit(1) }
                        }
                    }
                } else {
                    Text("Nothing recorded yet.").font(.caption).foregroundStyle(.secondary)
                }
            }
            .padding(4).frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    // MARK: Raw write

    /// nil = the core would accept this write. Otherwise the reason it is disabled.
    private func gate(_ d: RegisterDefinition, bytes: [UInt8]?) -> String? {
        let p = SafetyPolicy(session.definition)
        guard let type = p.writableAddresses[d.address]?.sorted().first else {
            return d.isSensitive ? "Sensitive register: never written." : d.isClosed ? "Closed register: never written."
                : "No documented write command targets this register, so raw writes are refused."
        }
        guard let bytes, !bytes.isEmpty else { return "Enter hex bytes, for example 02." }
        do {
            try p.checkRawWrite(address: d.address, bytes: bytes, type: type, allowRestricted: session.allowRestricted)
            return nil
        } catch {
            return error.errorDescription
        }
    }

    private func rawWrite(_ d: RegisterDefinition) -> some View {
        let bytes = Hex.bytes(rawHex)
        let reason = gate(d, bytes: bytes)
        let key = "raw " + d.addressText
        return GroupBox("Raw write") {
            VStack(alignment: .leading, spacing: 8) {
                HStack {
                    TextField("hex bytes", text: $rawHex).font(.system(.body, design: .monospaced)).textFieldStyle(.roundedBorder)
                    Button("Review & send…") {
                        if let bytes { Task { await model.runner.runRaw(address: d.address, bytes: bytes, session: session) } }
                    }
                    .disabled(reason != nil || !session.connectionState.isConnected || model.runner.busy.contains(key))
                }
                if let reason {
                    Label(reason, systemImage: "lock.fill").font(.caption).foregroundStyle(.secondary)
                } else if !session.connectionState.isConnected {
                    Label("Not connected.", systemImage: "bolt.slash").font(.caption).foregroundStyle(.secondary)
                } else {
                    Label("Allowed by the core. Replaces every byte; the sheet shows before and after.", systemImage: "checkmark.shield").font(.caption).foregroundStyle(.secondary)
                }
                if let r = model.runner.results[key] {
                    if let rep = r.report { ReportView(report: rep) }
                    else if let m = r.message { Text(m).font(.caption).foregroundStyle(r.isError ? .red : .secondary) }
                }
            }
            .padding(4)
        }
    }
}

private extension String {
    func leftPad(_ n: Int) -> String { String(repeating: "0", count: max(0, n - count)) + self }
}
