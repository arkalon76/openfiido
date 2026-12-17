import Foundation
import AppKit
import FiidoKit
import SwiftUI
import UniformTypeIdentifiers

struct LogsView: View {
    @Environment(FiidoSession.self) private var session
    @Environment(AppModel.self) private var model
    @State private var files: [URL] = []
    @State private var status: String?

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                PaneHeader(title: "Logs & Sessions", subtitle: "Every frame, command and marker is written to a JSONL file that fiidoscan analyze can read.")

                GroupBox("Current session") {
                    VStack(alignment: .leading, spacing: 8) {
                        HStack {
                            Image(systemName: "record.circle").foregroundStyle(session.logFileURL != nil ? .red : .secondary)
                            if let url = session.logFileURL {
                                Text(url.path).font(.system(.callout, design: .monospaced)).textSelection(.enabled).lineLimit(2)
                            } else {
                                Text("No log file yet. A file is created when a connection starts.").foregroundStyle(.secondary)
                            }
                            Spacer()
                            Button("Reveal in Finder") { if let u = session.logFileURL { NSWorkspace.shared.activateFileViewerSelecting([u]) } }
                                .disabled(session.logFileURL == nil)
                        }
                        Text("\(session.log.recordCount) records · \(session.log.sessionFiles.count) file(s) this session")
                            .font(.caption).foregroundStyle(.secondary)
                        HStack {
                            Button("Export JSONL…") { export(csv: false) }.disabled(session.log.sessionFiles.isEmpty)
                            Button("Export CSV…") { export(csv: true) }.disabled(session.log.sessionFiles.isEmpty)
                            Text("Export covers the current session's file(s).").font(.caption).foregroundStyle(.secondary)
                        }
                        if let status { Text(status).font(.caption).foregroundStyle(.secondary) }
                    }
                    .padding(6)
                }

                GroupBox("Protocol file") {
                    VStack(alignment: .leading, spacing: 8) {
                        Grid(alignment: .leading, horizontalSpacing: 12, verticalSpacing: 3) {
                            GridRow { Text("name").foregroundStyle(.secondary); Text("\(session.definition.name) v\(session.definition.version)") }
                            GridRow { Text("source").foregroundStyle(.secondary); Text(session.definition.source?.path ?? "bundled fiido.json").textSelection(.enabled) }
                            GridRow { Text("size").foregroundStyle(.secondary); Text("\(session.definition.registers.count) registers · \(session.definition.commands.count) commands") }
                        }
                        .font(.callout)
                        if !session.definition.warnings.isEmpty {
                            DisclosureGroup("\(session.definition.warnings.count) warning(s) while loading") {
                                ForEach(session.definition.warnings, id: \.self) { Text($0).font(.caption).foregroundStyle(.orange) }
                            }
                        }
                        HStack {
                            Button("Reload protocol file…", action: reload).disabled(session.connectionState.isConnected)
                            if session.connectionState.isConnected {
                                Text("Disconnect first: the protocol can only be reloaded while disconnected.").font(.caption).foregroundStyle(.secondary)
                            } else {
                                Text(".yaml (needs uv or python3 with pyyaml) or the converted .json").font(.caption).foregroundStyle(.secondary)
                            }
                        }
                    }
                    .padding(6)
                }

                GroupBox("Past sessions (\(files.count))") {
                    VStack(alignment: .leading, spacing: 0) {
                        HStack {
                            Text(SessionLog.defaultDirectory.path).font(.system(.caption, design: .monospaced)).foregroundStyle(.secondary)
                            Spacer()
                            Button { refresh() } label: { Label("Refresh", systemImage: "arrow.clockwise") }
                            Button("Open folder") { NSWorkspace.shared.open(SessionLog.defaultDirectory) }
                        }
                        .padding(.bottom, 6)
                        if files.isEmpty {
                            Text("No log files yet.").foregroundStyle(.secondary).padding(.vertical, 8)
                        }
                        ForEach(files, id: \.self) { f in
                            HStack {
                                Image(systemName: f == session.logFileURL ? "record.circle" : "doc.text").foregroundStyle(f == session.logFileURL ? .red : .secondary)
                                Text(f.lastPathComponent).font(.system(.callout, design: .monospaced))
                                Spacer()
                                Text(Fmt.size(size(f))).font(.caption).foregroundStyle(.secondary)
                                Button { NSWorkspace.shared.activateFileViewerSelecting([f]) } label: { Image(systemName: "magnifyingglass.circle") }
                                    .buttonStyle(.plain).help("Reveal in Finder")
                            }
                            .padding(.vertical, 3)
                            Divider()
                        }
                    }
                    .padding(6)
                }
            }
            .padding(20)
        }
        .onAppear(perform: refresh)
    }

    private func refresh() { files = SessionLog.logFiles() }

    private func size(_ u: URL) -> Int { (try? u.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0 }

    private func export(csv: Bool) {
        let p = NSSavePanel()
        p.nameFieldStringValue = (session.logFileURL?.deletingPathExtension().lastPathComponent ?? "openfiido") + (csv ? ".csv" : "-export.jsonl")
        p.allowedContentTypes = csv ? [.commaSeparatedText] : [UTType(filenameExtension: "jsonl") ?? .json]
        guard p.runModal() == .OK, let url = p.url else { return }
        do {
            if csv { try session.exportCSV(to: url) } else { try session.exportJSONL(to: url) }
            status = "Exported to \(url.path)"
        } catch { model.report(error) }
    }

    private func reload() {
        let p = NSOpenPanel()
        p.allowedContentTypes = [UTType(filenameExtension: "yaml") ?? .data, UTType(filenameExtension: "yml") ?? .data, .json]
        p.allowsMultipleSelection = false
        p.message = "Choose a protocol file (fiido.yaml or fiido.json)"
        guard p.runModal() == .OK, let url = p.url else { return }
        status = "Loading \(url.lastPathComponent)…"
        Task {
            do {
                try await session.reloadProtocol(from: url)
                status = "Loaded \(url.lastPathComponent): \(session.definition.registers.count) registers, \(session.definition.commands.count) commands"
            } catch {
                status = nil
                model.report(error)
            }
        }
    }
}
