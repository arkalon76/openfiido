import Foundation
import AppKit
import FiidoKit
import SwiftUI

struct ConsoleView: View {
    enum Filter: String, CaseIterable, Identifiable {
        case all = "All", frames = "Frames", tx = "TX", rx = "RX", events = "Events"
        var id: String { rawValue }
    }

    @Environment(FiidoSession.self) private var session
    @State private var console = ConsoleModel()
    @State private var filter: Filter = .frames
    @State private var search = ""
    @State private var paused = false
    @State private var frozen: [LogRow] = []
    @State private var rawLog = false
    @State private var selection = Set<Int>()

    private var source: [LogRow] { paused ? frozen : console.rows }

    private var visible: [LogRow] {
        let q = search.lowercased()
        return source.filter { r in
            if !rawLog, ConsoleModel.noisy.contains(r.event) { return false }
            switch filter {
            case .all: break
            case .frames: if r.kind != .tx && r.kind != .rx && r.kind != .mark { return false }
            case .tx: if r.kind != .tx { return false }
            case .rx: if r.kind != .rx { return false }
            case .events: if r.kind == .tx || r.kind == .rx { return false }
            }
            guard !q.isEmpty else { return true }
            return (r.hex ?? "").lowercased().contains(q) || r.identity.lowercased().contains(q) || r.summary.lowercased().contains(q) || r.event.contains(q)
        }
    }

    var body: some View {
        VStack(spacing: 0) {
            toolbar
            Divider()
            let rows = visible
            ScrollViewReader { proxy in
                List(rows, selection: $selection) { r in
                    RowView(row: r)
                        .listRowInsets(EdgeInsets(top: 1, leading: 8, bottom: 1, trailing: 8))
                        .id(r.id)
                }
                .listStyle(.plain)
                .font(.system(size: 11, design: .monospaced))
                .onChange(of: rows.last?.id) { _, id in
                    if !paused, let id { proxy.scrollTo(id, anchor: .bottom) }
                }
            }
            Divider()
            SendBox()
        }
        .task {
            while !Task.isCancelled {
                console.refresh(session: session)
                try? await Task.sleep(for: .milliseconds(400))
            }
        }
    }

    private var toolbar: some View {
        HStack(spacing: 10) {
            Picker("Filter", selection: $filter) {
                ForEach(Filter.allCases) { Text($0.rawValue).tag($0) }
            }
            .pickerStyle(.segmented).frame(width: 300).labelsHidden()
            TextField("Search", text: $search).textFieldStyle(.roundedBorder).frame(maxWidth: 220)
            Toggle("Raw log", isOn: $rawLog).help("Also show chunks, register dumps, GATT and advertisements")
            Spacer()
            Text("\(visible.count) rows").font(.caption).foregroundStyle(.secondary)
            Button {
                if paused { paused = false } else { frozen = console.rows; paused = true }
            } label: { Label(paused ? "Resume" : "Pause", systemImage: paused ? "play.fill" : "pause.fill") }
            Button { copy() } label: { Label(selection.isEmpty ? "Copy all" : "Copy selected", systemImage: "doc.on.doc") }
        }
        .padding(8)
    }

    private func copy() {
        let rows = visible
        let chosen = selection.isEmpty ? rows : rows.filter { selection.contains($0.id) }
        NSPasteboard.general.clearContents()
        NSPasteboard.general.setString(chosen.map(\.copyText).joined(separator: "\n"), forType: .string)
    }
}

private struct RowView: View {
    let row: LogRow

    var body: some View {
        HStack(spacing: 8) {
            Text(Fmt.clockMs(row.date)).foregroundStyle(.secondary).frame(width: 96, alignment: .leading)
            Image(systemName: row.directionSymbol)
                .foregroundStyle(color).frame(width: 16)
                .help(row.event)
            if let hex = row.hex {
                HexText(hex: hex, bad: row.checksumBad, font: .system(size: 11, design: .monospaced))
                    .frame(width: 330, alignment: .leading)
            } else {
                Text(row.event).foregroundStyle(color).frame(width: 330, alignment: .leading)
            }
            Text(row.identity).foregroundStyle(.primary).frame(width: 210, alignment: .leading).lineLimit(1)
            Text(row.summary).foregroundStyle(.secondary).lineLimit(1)
            Spacer(minLength: 0)
        }
        .padding(.vertical, 1)
        .background(row.kind == .mark ? Color.yellow.opacity(0.2) : .clear)
    }

    private var color: Color {
        switch row.kind {
        case .tx: .blue
        case .rx: .green
        case .mark: .yellow
        case .problem: .red
        case .event: .secondary
        }
    }
}

// MARK: - Send box

/// Accepts only documented command names with arguments. No arbitrary hex.
struct SendBox: View {
    @Environment(FiidoSession.self) private var session
    @Environment(AppModel.self) private var model
    @State private var text = ""
    @State private var message: String?
    @State private var busy = false
    @FocusState private var focused: Bool

    private var tokens: [String] { text.split(separator: " ", omittingEmptySubsequences: true).map(String.init) }
    private var hasTrailingSpace: Bool { text.last == " " }

    private var suggestions: [CommandDefinition] {
        guard !hasTrailingSpace, tokens.count <= 1 else { return [] }
        let p = (tokens.first ?? "").lowercased()
        return session.commands.filter { p.isEmpty || $0.name.lowercased().hasPrefix(p) || $0.name.lowercased().contains(p) }.prefix(8).map { $0 }
    }

    private var current: CommandDefinition? { tokens.first.flatMap { session.definition.command(named: $0) } }

    private var usage: String? {
        guard let c = current else { return nil }
        let ps = c.params.map { p -> String in
            if !p.enumLabels.isEmpty { return "\(p.name)=\(p.enumLabels.keys.sorted().map(String.init).joined(separator: "|"))" }
            return "\(p.name)=\(p.min.map(String.init) ?? "n")…\(p.max.map(String.init) ?? "n")"
        }
        return ([c.name] + ps).joined(separator: " ") + (c.isClosed ? "  (closed, cannot be sent)" : c.isQuery ? "  (read)" : "  (asks for confirmation)")
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            if !suggestions.isEmpty {
                ScrollView(.horizontal) {
                    HStack(spacing: 6) {
                        ForEach(suggestions) { c in
                            Button { text = c.name + (c.params.isEmpty ? "" : " ") ; focused = true } label: {
                                HStack(spacing: 4) { Text(c.name).font(.system(size: 11, design: .monospaced)); Circle().fill(c.badge.color).frame(width: 6, height: 6) }
                            }
                            .buttonStyle(.bordered).controlSize(.small)
                        }
                    }
                }
                .scrollIndicators(.hidden)
            }
            HStack {
                Image(systemName: "chevron.right.2").foregroundStyle(.secondary)
                TextField("Documented command, e.g. set_assist level=3 · read_status · light_on   (Tab completes)", text: $text)
                    .textFieldStyle(.plain).font(.system(size: 12, design: .monospaced))
                    .focused($focused)
                    .onSubmit(send)
                    .onKeyPress(.tab) {
                        if let s = suggestions.first { text = s.name + (s.params.isEmpty ? "" : " "); return .handled }
                        return .ignored
                    }
                Button("Send", action: send).disabled(current == nil || busy || !session.connectionState.isConnected)
            }
            if let usage { Text(usage).font(.system(size: 10, design: .monospaced)).foregroundStyle(.secondary) }
            else { Text("Only documented command names are accepted. Arbitrary hex cannot be sent from this app.").font(.caption2).foregroundStyle(.tertiary) }
            if let message { Text(message).font(.caption).foregroundStyle(.orange) }
        }
        .padding(8)
        .background(.bar)
    }

    private func send() {
        message = nil
        guard let name = tokens.first else { return }
        guard let c = session.definition.command(named: name) else {
            message = "“\(name)” is not a documented command."
            return
        }
        guard !c.isClosed else { message = "\(name) is closed and cannot be sent."; return }
        var args: [String: CommandArgument] = [:]
        var positional = c.params.makeIterator()
        for t in tokens.dropFirst() {
            let parts = t.split(separator: "=", maxSplits: 1).map(String.init)
            let pname: String
            let raw: String
            if parts.count == 2 { pname = parts[0]; raw = parts[1] } else if let p = positional.next() { pname = p.name; raw = t } else {
                message = "Too many arguments."
                return
            }
            guard c.params.contains(where: { $0.name == pname }) else { message = "\(name) has no parameter “\(pname)”."; return }
            args[pname] = JSONValue.parseInt(raw).map { .value($0) } ?? .label(raw)
        }
        for p in c.params where args[p.name] == nil && p.defaultValue == nil {
            message = "Missing parameter “\(p.name)”."
            return
        }
        busy = true
        Task {
            await model.runner.run(c, arguments: args, session: session)
            busy = false
            if let r = model.runner.results[name] {
                if let rep = r.report { message = "\(name): \(rep.outcome.title) (\(Fmt.bytes(rep.before)) → \(Fmt.bytes(rep.after)))" }
                else if let rd = r.read { message = "\(name): read \(rd.bytes.count) bytes in \(rd.latency.millisecondsText)" }
                else { message = r.message }
            }
            text = ""
        }
    }
}
