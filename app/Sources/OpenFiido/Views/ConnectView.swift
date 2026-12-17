import AppKit
import Foundation
import FiidoKit
import SwiftUI

/// Connect screen. One clear path (checklist → Find my bike → Connect), with the technical
/// knobs under "Advanced" and the simulator as a secondary option at the bottom.
struct ConnectView: View {
    @Environment(AppModel.self) private var model
    @Environment(FiidoSession.self) private var session

    /// The last bike connected over Bluetooth (CoreBluetooth's per-Mac peripheral UUID, not the
    /// bike's MAC address).
    @AppStorage("connect.rememberedBikeID") private var rememberedID = ""
    @AppStorage("connect.rememberedBikeName") private var rememberedName = ""
    /// Connect to the remembered bike as soon as a scan finds it.
    @AppStorage("connect.autoConnectRemembered") private var autoConnectRemembered = true
    @State private var showAdvanced = false
    /// Set after a scan has run for a while without finding a bike.
    @State private var scanIsSlow = false
    /// One automatic connect attempt per scan, so a failing bike is not retried in a loop.
    @State private var autoConnectTried = false

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 18) {
                PaneHeader(title: "Connect", subtitle: subtitle)

                if session.connectionState.isConnected {
                    connectedCard
                } else if case .connecting = session.connectionState {
                    progressCard
                } else if case .reconnecting = session.connectionState {
                    progressCard
                } else {
                    if case let .failed(message) = session.connectionState { failedCard(message) }
                    bluetoothProblem
                    checklist
                    findSection
                }

                advancedSection
                simulatorSection
            }
            .padding(20)
            .frame(maxWidth: 820, alignment: .leading)
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .onAppear(perform: autoScanOnce)
        .onDisappear { if !session.connectionState.isConnected { session.stopScan() } }
        .onChange(of: session.isScanning) { _, scanning in
            if scanning { autoConnectTried = false }
        }
        .task(id: session.isScanning) {
            scanIsSlow = false
            guard session.isScanning else { return }
            try? await Task.sleep(for: .seconds(8))
            if !Task.isCancelled { scanIsSlow = true }
        }
        .onChange(of: session.devices) { _, _ in autoConnectIfRemembered() }
        .onChange(of: session.connectedDevice?.id) { _, _ in rememberConnectedBike() }
    }

    private var subtitle: String {
        session.transportChoice == .simulator && session.connectionState.isConnected
            ? "Connected to the simulated bike"
            : "Connect to your Fiido over Bluetooth"
    }

    // MARK: Connected

    private var connectedCard: some View {
        @Bindable var session = session
        let d = session.connectedDevice
        return VStack(alignment: .leading, spacing: 14) {
            HStack(spacing: 14) {
                Image(systemName: session.transportChoice == .simulator ? "cpu" : "bicycle")
                    .font(.system(size: 28)).foregroundStyle(.green)
                    .frame(width: 52, height: 52)
                    .background(.green.opacity(0.12), in: RoundedRectangle(cornerRadius: 12))
                VStack(alignment: .leading, spacing: 3) {
                    HStack(spacing: 6) {
                        Circle().fill(.green).frame(width: 8, height: 8)
                        Text("Connected").font(.subheadline.weight(.medium)).foregroundStyle(.green)
                    }
                    Text(d?.name ?? "Bike").font(.title2.weight(.semibold))
                    if let d, session.transportChoice == .bluetooth {
                        SignalLabel(rssi: d.rssi)
                    } else {
                        Text("Simulated, no radio. Writes are safe.").font(.callout).foregroundStyle(.secondary)
                    }
                }
                Spacer()
                VStack(alignment: .trailing, spacing: 8) {
                    Button(role: .destructive) { Task { await session.disconnect() } } label: {
                        Label("Disconnect", systemImage: "xmark.circle")
                    }
                    .controlSize(.large)
                    Button("Reconnect") { Task { await session.reconnect() } }
                        .buttonStyle(.link)
                        .help("Drop the link and connect again to the same bike")
                }
            }

            Divider()

            HStack(spacing: 10) {
                Text("Next:").foregroundStyle(.secondary)
                Button { model.selection = .dashboard } label: { Label("Dashboard", systemImage: SidebarItem.dashboard.symbol) }
                Button { model.selection = .controls } label: { Label("Controls", systemImage: SidebarItem.controls.symbol) }
                Button { model.selection = .registers } label: { Label("Registers", systemImage: SidebarItem.registers.symbol) }
                Spacer()
                Toggle("Reconnect if the link drops", isOn: $session.autoReconnect)
                    .toggleStyle(.switch).controlSize(.small)
                    .help("Tries 3 times after an unexpected disconnect")
            }
        }
        .padding(18)
        .cardBackground(tint: .green)
    }

    private var progressCard: some View {
        HStack(spacing: 14) {
            ProgressView().controlSize(.regular)
            VStack(alignment: .leading, spacing: 2) {
                Text(progressTitle).font(.title3.weight(.semibold))
                Text("This usually takes a few seconds.").font(.callout).foregroundStyle(.secondary)
            }
            Spacer()
            Button("Cancel") { Task { await session.disconnect() } }
        }
        .padding(18)
        .cardBackground(tint: .orange)
    }

    private var progressTitle: String {
        switch session.connectionState {
        case let .connecting(n): "Connecting to \(n)…"
        case let .reconnecting(a): "Link lost, reconnecting (try \(a) of 3)…"
        default: "Working…"
        }
    }

    private func failedCard(_ message: String) -> some View {
        HStack(alignment: .top, spacing: 12) {
            Image(systemName: "exclamationmark.octagon.fill").font(.title2).foregroundStyle(.red)
            VStack(alignment: .leading, spacing: 4) {
                Text("Couldn't connect").font(.headline)
                Text(message).font(.callout).foregroundStyle(.secondary).textSelection(.enabled)
                Text("Most often the Fiido phone app still holds the connection, or the bike went to sleep.")
                    .font(.callout).foregroundStyle(.secondary)
            }
            Spacer()
            Button("Search again") { findBike() }
        }
        .padding(14)
        .cardBackground(tint: .red)
    }

    // MARK: Not connected

    /// Shown when macOS reports Bluetooth off or not allowed, with the way to fix it.
    @ViewBuilder
    private var bluetoothProblem: some View {
        switch session.bluetoothState {
        case .poweredOff:
            problem("Bluetooth is off", "Turn Bluetooth on in Control Center or System Settings, then search again.",
                    settings: "x-apple.systempreferences:com.apple.BluetoothSettings")
        case .unauthorized:
            problem("OpenFiido isn't allowed to use Bluetooth",
                    "Allow it in System Settings › Privacy & Security › Bluetooth, then quit and reopen OpenFiido.",
                    settings: "x-apple.systempreferences:com.apple.preference.security?Privacy_Bluetooth")
        case .unsupported:
            problem("This Mac has no Bluetooth LE", "Use the simulated bike below instead.", settings: nil)
        default:
            EmptyView()
        }
    }

    private func problem(_ title: String, _ text: String, settings: String?) -> some View {
        HStack(alignment: .top, spacing: 12) {
            Image(systemName: "antenna.radiowaves.left.and.right.slash").font(.title2).foregroundStyle(.orange)
            VStack(alignment: .leading, spacing: 4) {
                Text(title).font(.headline)
                Text(text).font(.callout).foregroundStyle(.secondary)
            }
            Spacer()
            if let settings, let url = URL(string: settings) {
                Button("Open Settings") { NSWorkspace.shared.open(url) }
            }
        }
        .padding(14)
        .cardBackground(tint: .orange)
    }

    private var checklist: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text("Before you connect").font(.headline)
            Step(number: 1, title: "Turn the bike on", detail: "The display should be lit. The bike stops advertising when it sleeps.")
            Step(number: 2, title: "Close the Fiido app on your phone",
                 detail: "The bike accepts only one Bluetooth connection. If it still won't show up, turn off Bluetooth on the phone.")
            Step(number: 3, title: "Stay close", detail: "Within a few metres of the bike works best.")
        }
    }

    private var findSection: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 12) {
                if session.isScanning {
                    Button { session.stopScan() } label: {
                        Label("Stop searching", systemImage: "stop.fill").frame(minWidth: 150)
                    }
                    .controlSize(.large)
                    ProgressView().controlSize(.small)
                    Text("Searching for Fiido bikes…").foregroundStyle(.secondary)
                } else {
                    Button(action: findBike) {
                        Label("Find my bike", systemImage: "magnifyingglass").frame(minWidth: 150)
                    }
                    .buttonStyle(.borderedProminent).controlSize(.large)
                    .keyboardShortcut(.defaultAction)
                }
                Spacer()
            }

            ForEach(bikes) { d in bikeRow(d) }

            if bikes.isEmpty, session.isScanning, scanIsSlow {
                Callout(symbol: "questionmark.circle",
                        text: "No bike found yet. Check that the display is on and that the phone app is closed. If your bike has a custom name, open Advanced and turn on \"Show other devices\".",
                        tint: .blue)
            }

            if !rememberedID.isEmpty {
                HStack(spacing: 8) {
                    Toggle("Connect automatically when \(rememberedName.isEmpty ? "my bike" : rememberedName) is found",
                           isOn: $autoConnectRemembered)
                        .toggleStyle(.checkbox)
                    Button("Forget") { rememberedID = ""; rememberedName = "" }
                        .buttonStyle(.link).font(.callout)
                }
                .font(.callout)
            }
        }
    }

    /// Fiido bikes seen by the scan, remembered bike first.
    private var bikes: [DiscoveredDevice] {
        session.devices.filter(\.isFiido).sorted { a, b in
            (a.id == rememberedID) != (b.id == rememberedID) ? a.id == rememberedID : a.rssi > b.rssi
        }
    }

    private func bikeRow(_ d: DiscoveredDevice) -> some View {
        HStack(spacing: 14) {
            Image(systemName: "bicycle").font(.title2).foregroundStyle(.tint)
                .frame(width: 44, height: 44)
                .background(.tint.opacity(0.12), in: RoundedRectangle(cornerRadius: 10))
            VStack(alignment: .leading, spacing: 3) {
                HStack(spacing: 6) {
                    Text(d.name ?? "Unnamed Fiido").font(.headline)
                    if d.id == rememberedID { StatusBadge(kind: .verified, text: "Your bike") }
                }
                SignalLabel(rssi: d.rssi)
            }
            Spacer()
            Button("Connect") { Task { await session.connect(d) } }
                .buttonStyle(.borderedProminent).controlSize(.large)
        }
        .padding(12)
        .cardBackground(tint: .accentColor)
    }

    // MARK: Advanced

    private var advancedSection: some View {
        DisclosureGroup(isExpanded: $showAdvanced) {
            VStack(alignment: .leading, spacing: 12) {
                Grid(alignment: .leading, horizontalSpacing: 16, verticalSpacing: 8) {
                    GridRow {
                        Text("Bluetooth adapter").foregroundStyle(.secondary)
                        Text(adapterText)
                    }
                    GridRow {
                        Text("Protocol").foregroundStyle(.secondary)
                        Text("\(session.definition.name) v\(session.definition.version)\(session.isBundledProtocol ? "" : " (custom file)")")
                    }
                    if let d = session.connectedDevice {
                        GridRow {
                            Text("Device ID").foregroundStyle(.secondary)
                            MonoText(d.id, size: 11).textSelection(.enabled)
                        }
                        GridRow {
                            Text("Signal").foregroundStyle(.secondary)
                            Text("\(d.rssi) dBm at connect").monospacedDigit()
                        }
                    }
                }
                .font(.callout)

                Divider()

                Text("Scan filters").font(.subheadline.weight(.semibold))
                Toggle("Show other devices (not only Fiido bikes)", isOn: Binding(
                    get: { !session.scanFilter.fiidoOnly }, set: { session.scanFilter.fiidoOnly = !$0 }))
                Toggle("Ask macOS for the Fiido service only (faster, may miss bikes that don't advertise it)", isOn: Binding(
                    get: { session.scanFilter.advertisedServiceOnly }, set: { session.scanFilter.advertisedServiceOnly = $0 }))
                    .help("Takes effect on the next search")
                HStack(spacing: 8) {
                    Text("Hide weaker than")
                    Slider(value: Binding(get: { Double(session.scanFilter.minimumRSSI) },
                                          set: { session.scanFilter.minimumRSSI = Int($0) }),
                           in: -100 ... -30, step: 5)
                        .frame(width: 180)
                    Text("\(session.scanFilter.minimumRSSI) dBm").monospacedDigit().foregroundStyle(.secondary)
                }
                .font(.callout)

                if !session.scanFilter.fiidoOnly { deviceTable }
            }
            .padding(.top, 8)
        } label: {
            Text("Advanced").font(.headline)
        }
    }

    private var adapterText: String {
        switch session.bluetoothState {
        case .unknown: "not checked yet (starts with the first search)"
        case .resetting: "resetting"
        case .unsupported: "not supported on this Mac"
        case .unauthorized: "not allowed for OpenFiido"
        case .poweredOff: "off"
        case .poweredOn: "on"
        }
    }

    /// Every device the scan sees (when "Show other devices" is on).
    private var deviceTable: some View {
        Group {
            if session.devices.isEmpty {
                Text(session.isScanning ? "Searching…" : "Nothing seen yet. Press Find my bike.")
                    .foregroundStyle(.secondary).frame(maxWidth: .infinity, minHeight: 60)
            } else {
                Table(session.devices) {
                    TableColumn("Name") { d in
                        HStack(spacing: 6) {
                            Text(d.name ?? "(no name)").foregroundStyle(d.name == nil ? .secondary : .primary)
                            if d.isFiido { StatusBadge(kind: .verified, text: "Fiido") }
                        }
                    }
                    TableColumn("Signal") { d in Text("\(d.rssi) dBm").monospacedDigit() }.width(80)
                    TableColumn("Device ID") { d in MonoText(d.id, size: 11) }
                    TableColumn("") { d in
                        Button("Connect") { Task { await session.connect(d) } }
                            .disabled(session.connectionState.isConnected)
                    }
                    .width(80)
                }
                .frame(height: min(CGFloat(session.devices.count) * 28 + 40, 280))
            }
        }
    }

    // MARK: Simulator

    private var simulatorSection: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 12) {
                Image(systemName: "cpu").font(.title3).foregroundStyle(.secondary)
                VStack(alignment: .leading, spacing: 2) {
                    Text("No bike nearby?").font(.headline)
                    Text("Try the app on a simulated \(session.definition.mock?.name ?? "Fiido_T2"). No radio, safe to write to.")
                        .font(.callout).foregroundStyle(.secondary)
                }
                Spacer()
                Button("Use simulated bike") {
                    Task {
                        session.stopScan()
                        await session.connectSimulator()
                    }
                }
                .disabled(session.connectionState.isConnected)
            }
            if session.transportChoice == .simulator, session.connectionState.isConnected {
                SimulatorRideToggle().padding(.leading, 34)
            }
        }
        .padding(14)
        .cardBackground(tint: .secondary)
    }

    // MARK: Actions

    private func findBike() {
        Task {
            if session.transportChoice != .bluetooth { await session.setTransport(.bluetooth) }
            session.startScan()
        }
    }

    private func autoScanOnce() {
        guard !model.didAutoScan, !session.connectionState.isConnected, !session.isScanning,
              session.transportChoice == .bluetooth else { return }
        model.didAutoScan = true
        findBike()
    }

    private func autoConnectIfRemembered() {
        guard autoConnectRemembered, !autoConnectTried, !rememberedID.isEmpty, session.isScanning,
              session.transportChoice == .bluetooth, session.connectionState == .disconnected,
              // Same UUID, still advertising as a Fiido, and under the remembered name: a
              // spoofed address alone is not enough to connect without the user.
              let d = session.devices.first(where: {
                  $0.id == rememberedID && $0.isFiido && (rememberedName.isEmpty || $0.name == rememberedName)
              }) else { return }
        autoConnectTried = true
        Task { await session.connect(d) }
    }

    private func rememberConnectedBike() {
        guard session.transportChoice == .bluetooth, let d = session.connectedDevice else { return }
        rememberedID = d.id
        rememberedName = String((d.name ?? "").prefix(40))
    }
}

/// A numbered checklist step.
private struct Step: View {
    let number: Int
    let title: String
    let detail: String
    var body: some View {
        HStack(alignment: .top, spacing: 10) {
            Text("\(number)")
                .font(.callout.weight(.semibold)).foregroundStyle(.white)
                .frame(width: 22, height: 22)
                .background(.tint, in: Circle())
            VStack(alignment: .leading, spacing: 1) {
                Text(title).font(.body.weight(.medium))
                Text(detail).font(.callout).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
            }
        }
    }
}

/// Signal bars plus a plain word (and the dBm value for power users).
struct SignalLabel: View {
    let rssi: Int
    var body: some View {
        HStack(spacing: 5) {
            Image(systemName: "cellularbars", variableValue: min(max(Double(rssi + 100) / 50, 0.05), 1))
            Text(word)
            Text("\(rssi) dBm").monospacedDigit().foregroundStyle(.tertiary)
        }
        .font(.callout).foregroundStyle(.secondary)
    }

    private var word: String {
        switch rssi {
        case (-65)...: "Strong signal"
        case (-80)...: "Good signal"
        default: "Weak signal, move closer"
        }
    }
}

private extension View {
    func cardBackground(tint: Color) -> some View {
        background(tint.opacity(0.06), in: RoundedRectangle(cornerRadius: 12))
            .overlay(RoundedRectangle(cornerRadius: 12).strokeBorder(tint.opacity(0.25)))
    }
}

/// Demo control for the simulator: makes it behave as if riding (speed, trip, odometer move).
struct SimulatorRideToggle: View {
    @Environment(FiidoSession.self) private var session
    @State private var riding = false

    var body: some View {
        Toggle("Simulate riding (speed, trip and odometer move)", isOn: $riding)
            .onChange(of: riding) { _, on in
                Task { await session.simulatedBike?.setRiding(on) }
            }
    }
}
