import Foundation
import FiidoKit
import SwiftUI

struct RootView: View {
    @Environment(AppModel.self) private var model
    @Environment(FiidoSession.self) private var session

    var body: some View {
        @Bindable var model = model
        NavigationSplitView {
            // Rows must be tagged with SidebarItem itself. List(data:) over an Identifiable type
            // tags rows with `id` (a String), which never matches a SidebarItem selection, so
            // clicks did nothing and no row was highlighted. Deselecting (nil) keeps the section.
            List(selection: Binding<SidebarItem?>(
                get: { model.selection },
                set: { if let item = $0 { model.selection = item } }
            )) {
                ForEach(SidebarItem.allCases, id: \.self) { item in
                    Label(item.title, systemImage: item.symbol)
                        .badge(sidebarBadge(item))
                        .tag(item)
                }
            }
            .navigationSplitViewColumnWidth(min: 170, ideal: 190, max: 240)
            .listStyle(.sidebar)
        } detail: {
            detail(model.selection)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .safeAreaInset(edge: .top, spacing: 0) { ErrorBanner() }
                .safeAreaInset(edge: .bottom, spacing: 0) { StatusBar() }
        }
        .toolbar { MainToolbar() }
        // The setter ignores dismissal: by the time SwiftUI reports nil, `current` may already be
        // the next queued request. The sheet answers its own request by id (buttons, and
        // Cancel on disappear), so a dismissal can never cancel a different confirmation.
        .sheet(item: Binding(get: { model.confirm.current }, set: { _ in })) { pending in
            ConfirmSheet(pending: pending)
                .interactiveDismissDisabled()
                .onDisappear { model.confirm.resolve(id: pending.id, false) }
        }
        .onChange(of: session.snapshot.lastUpdate) { _, _ in model.tracker.ingest(session.snapshot) }
        .onChange(of: session.lastSweep?.startedAt) { _, _ in
            if let sw = session.lastSweep { model.tracker.ingest(sweep: sw, definition: session.definition) }
        }
        .onChange(of: session.connectionState) { _, _ in model.connectionChanged() }
        .navigationTitle(model.selection.title)
    }

    private func sidebarBadge(_ item: SidebarItem) -> Text? {
        switch item {
        case .restricted: session.allowRestricted ? Text("ON") : nil
        case .markers: model.markers.markers.isEmpty ? nil : Text("\(model.markers.markers.count)")
        default: nil
        }
    }

    @ViewBuilder
    private func detail(_ item: SidebarItem) -> some View {
        switch item {
        case .connect: ConnectView()
        case .dashboard: DashboardView()
        case .controls: ControlsView()
        case .restricted: RestrictedView()
        case .registers: RegistersView()
        case .markers: MarkersView()
        case .console: ConsoleView()
        case .gatt: GATTView()
        case .logs: LogsView()
        }
    }
}

struct ErrorBanner: View {
    @Environment(AppModel.self) private var model

    var body: some View {
        if let e = model.bannerError {
            HStack(alignment: .top, spacing: 8) {
                Image(systemName: "exclamationmark.triangle.fill").foregroundStyle(.red)
                Text(e).font(.callout).textSelection(.enabled).frame(maxWidth: .infinity, alignment: .leading)
                Button { model.dismissError() } label: { Image(systemName: "xmark.circle.fill") }
                    .buttonStyle(.plain).foregroundStyle(.secondary).help("Dismiss")
            }
            .padding(.horizontal, 12).padding(.vertical, 8)
            .background(.red.opacity(0.12))
            .overlay(alignment: .bottom) { Divider() }
        }
    }
}

struct MainToolbar: ToolbarContent {
    @Environment(AppModel.self) private var model
    @Environment(FiidoSession.self) private var session

    var body: some ToolbarContent {
        ToolbarItemGroup(placement: .primaryAction) {
            if session.connectionState.isConnected {
                Button { Task { await session.disconnect() } } label: { Label("Disconnect", systemImage: "bolt.slash") }
                    .help("Disconnect (⇧⌘D)")
            } else {
                Button { model.selection = .connect } label: { Label("Connect", systemImage: "bolt") }
                    .help("Open the Connect screen (⌘K)")
            }
            Button { model.togglePolling() } label: {
                Label(session.isPolling ? "Stop polling" : "Start polling", systemImage: session.isPolling ? "pause.fill" : "play.fill")
            }
            .disabled(!session.connectionState.isConnected)
            .help(session.isPolling ? "Stop polling (⇧⌘P)" : "Start polling (⇧⌘P)")
            Button { model.sweep() } label: { Label("Sweep", systemImage: "waveform.path.ecg") }
                .disabled(!session.connectionState.isConnected || session.sweepProgress != nil)
                .help("Sweep 0x00–0xFF (⇧⌘R)")
            Button { model.focusMarkerField() } label: { Label("Marker", systemImage: "flag") }
                .help("Add a marker (⌘M)")
        }
    }
}

/// Connection, battery, speed, poll indicator, recording indicator.
struct StatusBar: View {
    @Environment(FiidoSession.self) private var session

    var body: some View {
        HStack(spacing: 14) {
            HStack(spacing: 5) {
                Circle().fill(stateColor).frame(width: 8, height: 8)
                Text(stateText).lineLimit(1)
                if session.transportChoice == .simulator { Chip(text: "simulated") }
                if !session.isBundledProtocol {
                    Label("custom protocol loaded", systemImage: "exclamationmark.triangle.fill")
                        .foregroundStyle(.orange)
                        .help(Text(verbatim: "A protocol file other than the bundled fiido.json is loaded (\(session.definition.source?.path ?? "unknown")). Built-in safety floors still apply."))
                }
            }
            Divider().frame(height: 12)
            Label(session.snapshot.batteryPercent.map { "\(Int($0)) %" } ?? "– %", systemImage: "battery.75percent")
            Label(session.snapshot.speedKmh.map { String(format: "%.1f km/h", $0) } ?? "– km/h", systemImage: "speedometer")
            Divider().frame(height: 12)
            HStack(spacing: 4) {
                Image(systemName: "arrow.triangle.2.circlepath")
                    .symbolEffect(.pulse, isActive: session.isPolling)
                    .foregroundStyle(session.isPolling ? Color.green : Color.secondary)
                Text(session.isPolling ? "polling" : "idle")
                if let l = session.latency.last { Text(l.millisecondsText).foregroundStyle(.secondary) }
            }
            HStack(spacing: 4) {
                Image(systemName: "record.circle").foregroundStyle(recording ? Color.red : Color.secondary)
                Text(recording ? "REC \(session.log.recordCount)" : "not recording")
            }
            .help(session.logFileURL?.path ?? "No log file yet")
            if let p = session.sweepProgress {
                ProgressView(value: p).frame(width: 80)
                Text("sweep \(Int(p * 100)) %")
            }
            Spacer()
            if session.allowRestricted {
                Label("RESTRICTED ALLOWED", systemImage: "exclamationmark.shield.fill")
                    .foregroundStyle(.white)
                    .padding(.horizontal, 6).padding(.vertical, 1)
                    .background(.red, in: Capsule())
            }
        }
        .font(.system(size: 11))
        .labelStyle(.titleAndIcon)
        .padding(.horizontal, 12).padding(.vertical, 5)
        .background(.bar)
        .overlay(alignment: .top) { Divider() }
    }

    private var recording: Bool { session.connectionState.isConnected && session.logFileURL != nil }

    private var stateText: String {
        switch session.connectionState {
        case .disconnected: "Disconnected"
        case let .connecting(n): "Connecting to \(n)…"
        case let .connected(n): "Connected: \(n)"
        case let .reconnecting(a): "Reconnecting (try \(a))…"
        case let .failed(m): "Failed: \(m)"
        }
    }

    private var stateColor: Color {
        switch session.connectionState {
        case .connected: .green
        case .connecting, .reconnecting: .orange
        case .failed: .red
        case .disconnected: .gray
        }
    }
}
