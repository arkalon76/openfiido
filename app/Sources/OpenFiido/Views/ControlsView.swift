import Foundation
import FiidoKit
import SwiftUI

enum ControlGrouping: String, CaseIterable, Identifiable {
    case function = "By function", status = "By status"
    var id: String { rawValue }
}

struct CommandSection: Identifiable {
    let title: String
    let symbol: String
    let commands: [CommandDefinition]
    var id: String { title }
}

struct ControlsView: View {
    @Environment(FiidoSession.self) private var session
    @State private var grouping: ControlGrouping = .function
    @State private var search = ""
    @State private var showHistory = true

    var body: some View {
        List {
            Section {
                RestrictedToggle()
                if !session.connectionState.isConnected {
                    Label("Not connected: sending is disabled.", systemImage: "bolt.slash").foregroundStyle(.secondary)
                }
            }
            ForEach(sections) { sec in
                Section {
                    ForEach(sec.commands) { c in
                        CommandRow(command: c).padding(.vertical, 4)
                    }
                } header: {
                    Label(sec.title, systemImage: sec.symbol).font(.headline)
                }
            }
        }
        .listStyle(.inset)
        .searchable(text: $search, placement: .toolbar, prompt: "Filter commands")
        .toolbar {
            ToolbarItem {
                Picker("Group", selection: $grouping) {
                    ForEach(ControlGrouping.allCases) { Text($0.rawValue).tag($0) }
                }
                .pickerStyle(.segmented)
            }
            ToolbarItem {
                Button { showHistory.toggle() } label: { Label("Command history", systemImage: "sidebar.trailing") }
            }
        }
        .inspector(isPresented: $showHistory) {
            VStack(alignment: .leading, spacing: 0) {
                Text("Command history").font(.headline).padding([.top, .horizontal], 12)
                Text("\(session.commandHistory.count) writes this session").font(.caption).foregroundStyle(.secondary).padding(.horizontal, 12)
                CommandHistoryView()
            }
            .inspectorColumnWidth(min: 280, ideal: 340, max: 460)
        }
    }

    // Function groups come from the register a command writes, by register name.
    // Anything not listed goes to "Other".
    private static let functionByRegister: [String: String] = [
        "assist_level": "Ride", "assist_levels": "Ride", "state": "Ride", "flags_2b": "Ride",
        "display_flags": "Display", "display_brightness": "Display", "flags_39": "Display", "flags_2c": "Display",
        "sound": "Horn",
    ]

    private static let symbols: [String: String] = [
        "Ride": "bicycle", "Display": "display", "Horn": "speaker.wave.2", "Restricted / legal": "exclamationmark.shield",
        "Experimental": "flask", "Reads": "arrow.down.circle", "Other": "ellipsis.circle", "Closed": "lock.fill",
        "Verified on T2": "checkmark.seal", "Documented": "book", "Unrated": "questionmark.circle",
    ]

    private func group(for c: CommandDefinition) -> String {
        if c.isClosed { return "Closed" }
        if c.isQuery { return "Reads" }
        switch grouping {
        case .function:
            if c.isRestricted { return "Restricted / legal" }
            if let a = c.targetAddress, let r = session.definition.register(at: a), let g = Self.functionByRegister[r.name] { return g }
            return "Other"
        case .status:
            if c.isRestricted { return "Restricted / legal" }
            switch c.badge {
            case .experimental: return "Experimental"
            case .verified: return "Verified on T2"
            case .documented: return "Documented"
            default: return "Unrated"
            }
        }
    }

    private var sections: [CommandSection] {
        let q = search.trimmingCharacters(in: .whitespaces).lowercased()
        let all = session.definition.commands.filter { c in
            q.isEmpty || c.name.lowercased().contains(q) || (c.summary ?? "").lowercased().contains(q) || (c.note ?? "").lowercased().contains(q)
        }
        let order = ["Ride", "Display", "Horn", "Other", "Verified on T2", "Documented", "Unrated", "Restricted / legal", "Experimental", "Reads", "Closed"]
        var buckets: [String: [CommandDefinition]] = [:]
        for c in all { buckets[group(for: c), default: []].append(c) }
        return order.compactMap { t in
            buckets[t].map { CommandSection(title: t, symbol: Self.symbols[t] ?? "circle", commands: $0) }
        }
    }
}

// MARK: - One command

struct CommandRow: View {
    @Environment(FiidoSession.self) private var session
    @Environment(AppModel.self) private var model
    let command: CommandDefinition
    @State private var values: [String: Int] = [:]
    @State private var showHelp = false

    private var availability: FiidoSession.CommandAvailability { session.availability(of: command) }
    private var isClosed: Bool { if case .closed = availability { true } else { command.isClosed } }

    var body: some View {
        HStack(alignment: .top, spacing: 12) {
            VStack(alignment: .leading, spacing: 5) {
                HStack(spacing: 6) {
                    if isClosed { Image(systemName: "lock.fill").foregroundStyle(.secondary) }
                    Text(command.name).font(.system(.body, design: .monospaced).weight(.medium))
                    StatusBadge(kind: command.badge)
                    if command.isRestricted { StatusBadge(kind: .restricted, text: "restricted: \(command.restricted ?? "")") }
                    if command.isQuery { Chip(text: "read", symbol: "arrow.down") }
                    if command.rmw != nil { Chip(text: "rmw", symbol: "arrow.triangle.2.circlepath") }
                    if let t = command.targetText { Chip(text: t) }
                    if let c = command.confidence { Chip(text: "conf \(c)") }
                    if let s = command.source { Chip(text: "src \(s)") }
                    Button { showHelp.toggle() } label: { Image(systemName: "info.circle") }
                        .buttonStyle(.plain).foregroundStyle(.secondary)
                        .popover(isPresented: $showHelp, arrowEdge: .trailing) { CommandHelp(command: command) }
                        .help("Sources, note and frame")
                }
                if let s = command.summary { Text(s).font(.callout).foregroundStyle(.secondary) }
                if isClosed {
                    Text("Closed, not accessible. Never sent by this app.").font(.caption).foregroundStyle(.secondary)
                } else {
                    if !command.params.isEmpty { paramControls }
                    if case let .needsRestrictedSwitch(r) = availability {
                        Label("Turn on “Allow restricted” to use this (\(r)).", systemImage: "lock.fill").font(.caption).foregroundStyle(.red)
                    }
                    if let n = command.note { Text(n).font(.caption).foregroundStyle(.tertiary).lineLimit(2) }
                    resultView
                }
            }
            Spacer(minLength: 8)
            if !isClosed { actionButton }
        }
        .opacity(isClosed ? 0.5 : 1)
        .onAppear(perform: seed)
    }

    private func seed() {
        for p in command.params where values[p.name] == nil {
            values[p.name] = p.defaultValue ?? p.min ?? p.enumLabels.keys.sorted().first ?? 0
        }
    }

    private var paramControls: some View {
        HStack(spacing: 14) {
            ForEach(command.params, id: \.name) { p in
                paramControl(p)
            }
        }
    }

    private func binding(_ p: CommandParameter, low: Int, high: Int) -> Binding<Int> {
        Binding<Int>(
            get: { values[p.name] ?? low },
            set: { values[p.name] = Swift.min(Swift.max($0, low), high) })
    }

    private func enumLabel(_ p: CommandParameter, _ k: Int) -> String {
        let l = p.enumLabels[k] ?? ""
        return l == "\(k)" || l.isEmpty ? "\(k)" : "\(l) (\(k))"
    }

    @ViewBuilder
    private func paramControl(_ p: CommandParameter) -> some View {
        HStack(spacing: 6) {
            Text(p.name).font(.caption).foregroundStyle(.secondary)
            if !p.enumLabels.isEmpty {
                let keys = p.enumLabels.keys.sorted()
                Picker(p.name, selection: binding(p, low: keys.first ?? 0, high: keys.last ?? 0)) {
                    ForEach(keys, id: \.self) { k in
                        Text(enumLabel(p, k)).tag(k)
                    }
                }
                .labelsHidden().frame(width: 150)
            } else {
                let r = range(p)
                let b = binding(p, low: r.lowerBound, high: r.upperBound)
                TextField(p.name, value: b, format: .number)
                    .textFieldStyle(.roundedBorder).frame(width: 64).multilineTextAlignment(.trailing)
                Stepper(p.name, value: b, in: r).labelsHidden()
                Text("\(r.lowerBound)…\(r.upperBound)").font(.caption2).foregroundStyle(.tertiary)
            }
        }
    }

    private func range(_ p: CommandParameter) -> ClosedRange<Int> {
        let size: Int
        switch p.type {
        case .u8, .i8, .bits: size = 1
        case .u16le, .u16be, .i16le, .i16be: size = 2
        case .u24le, .u24be: size = 3
        default: size = 4
        }
        let signed = [RegisterType.i8, .i16le, .i16be, .i32le, .i32be].contains(p.type)
        let lo: Int = p.min ?? (signed ? -(1 << (size * 8 - 1)) : 0)
        let natural: Int = signed ? (1 << (size * 8 - 1)) - 1 : Swift.min((1 << (size * 8)) - 1, 65535)
        let hi: Int = p.max ?? natural
        return lo ... Swift.max(lo, hi)
    }

    private var args: [String: CommandArgument] {
        var out: [String: CommandArgument] = [:]
        for p in command.params { out[p.name] = .value(values[p.name] ?? 0) }
        return out
    }

    private var actionButton: some View {
        let busy = model.runner.busy.contains(command.name)
        let canSend: Bool = {
            if !session.connectionState.isConnected { return false }
            if case .available = availability { return true }
            return false
        }()
        return Button {
            Task { await model.runner.run(command, arguments: args, session: session) }
        } label: {
            if busy { ProgressView().controlSize(.small) }
            else { Label(command.isQuery ? "Read" : "Review & send…", systemImage: command.isQuery ? "arrow.down.circle" : "paperplane") }
        }
        .disabled(!canSend || busy)
        .buttonStyle(.bordered)
        .controlSize(.regular)
        .tint(command.isRestricted ? .red : nil)
        .help(command.isQuery ? "Sends the documented read request" : "Shows exactly what will be written before anything is sent")
    }

    @ViewBuilder
    private var resultView: some View {
        if let r = model.runner.results[command.name] {
            if let rep = r.report {
                ReportView(report: rep)
            } else if let rd = r.read {
                ReadResultView(read: rd)
            } else if let m = r.message {
                Label(m, systemImage: r.isError ? "xmark.octagon.fill" : "minus.circle")
                    .font(.caption).foregroundStyle(r.isError ? .red : .secondary)
            }
        }
    }
}

struct CommandHelp: View {
    let command: CommandDefinition

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(command.name).font(.system(.headline, design: .monospaced))
            HStack { StatusBadge(kind: command.badge); if command.isRestricted { StatusBadge(kind: .restricted) } }
            Text(command.badge.explanation).font(.caption).foregroundStyle(.secondary)
            Divider()
            Grid(alignment: .leading, horizontalSpacing: 10, verticalSpacing: 4) {
                row("kind", command.kind.name)
                row("sources", command.source ?? "–")
                row("confidence", command.confidence ?? "–")
                if let f = command.frame {
                    row("frame", "type \(Hex.byte(f.type))" + (f.count.map { " n=\(Hex.byte($0))" } ?? "") + (f.address.map { " addr \(Hex.address(Int($0)))" } ?? ""))
                }
                if let p = command.payload { row("payload", Hex.string(p)) }
                if let r = command.rmw { row("read-modify-write", "set \(Hex.byte(r.set)) clear \(Hex.byte(r.clear))") }
                if let e = command.example { row("example", Hex.string(e)) }
                if let r = command.restricted { row("restricted", r) }
                if let t = command.timeout { row("timeout", "\(t) s") }
            }
            .font(.caption)
            if let n = command.note {
                Divider()
                Text(n).font(.callout).fixedSize(horizontal: false, vertical: true)
            }
        }
        .padding(14)
        .frame(width: 360)
    }

    private func row(_ k: String, _ v: String) -> some View {
        GridRow {
            Text(k).foregroundStyle(.secondary).gridColumnAlignment(.trailing)
            Text(v).font(.system(.caption, design: .monospaced)).textSelection(.enabled)
        }
    }
}
