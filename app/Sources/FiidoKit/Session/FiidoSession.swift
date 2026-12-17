import Foundation
import Observation

/// The façade the GUI uses. `@Observable` and `@MainActor`: SwiftUI views read its
/// properties directly and re-render when they change. All bike I/O happens in
/// ``BikeConnection`` (an actor); the session mirrors its results here.
@Observable
@MainActor
public final class FiidoSession {
    public enum TransportChoice: Sendable, Equatable {
        /// CoreBluetooth (``CoreBluetoothTransport/shared``).
        case bluetooth
        /// ``SimulatedBike``; never touches the radio.
        case simulator
    }

    public enum ConnectionState: Sendable, Equatable {
        case disconnected
        case connecting(String)
        case connected(String)
        case reconnecting(attempt: Int)
        case failed(String)

        public var isConnected: Bool { if case .connected = self { return true } else { return false } }
    }

    /// Why a command is or is not available in the UI.
    public enum CommandAvailability: Sendable, Equatable {
        case available
        /// Restricted: enable ``FiidoSession/allowRestricted`` first.
        case needsRestrictedSwitch(String)
        /// Closed area: never sent. The GUI should not offer it.
        case closed(String)
    }

    /// Scan filter (applied to what ``devices`` shows).
    public struct ScanFilter: Sendable, Equatable {
        public var fiidoOnly = true
        /// Hide devices weaker than this.
        public var minimumRSSI = -95
        /// Ask the OS to scan for the advertised Fiido service only.
        public var advertisedServiceOnly = false
        public init() {}
    }

    // MARK: State (observable)

    public private(set) var definition: ProtocolDefinition
    public private(set) var transportChoice: TransportChoice
    public private(set) var bluetoothState: BluetoothState = .unknown
    public private(set) var devices: [DiscoveredDevice] = []
    public private(set) var isScanning = false
    public var scanFilter = ScanFilter() { didSet { refreshDevices() } }
    public private(set) var connectionState: ConnectionState = .disconnected
    public private(set) var connectedDevice: DiscoveredDevice?
    public private(set) var snapshot = BikeSnapshot()
    public private(set) var history = TelemetryHistory()
    /// Last frames received (redacted), newest last.
    public private(set) var recentFrames: [IncomingFrame] = []
    public var recentFrameLimit = 300
    public private(set) var commandHistory: [CommandReport] = []
    public private(set) var latency = LatencyStats()
    public private(set) var lastSweep: SweepResult?
    public private(set) var sweepProgress: Double?
    public private(set) var gattServices: [GATTService] = []
    public private(set) var lastError: String?
    public private(set) var isPolling = false
    public var pollerConfiguration = PollerConfiguration() {
        didSet { if isPolling { startPolling() } }
    }
    /// Reconnect after an unexpected link loss (3 tries).
    public var autoReconnect = true

    /// The "allow restricted commands" switch. Off at every launch (never persisted); each
    /// restricted send still asks the confirm handler.
    public var allowRestricted: Bool = false {
        didSet {
            restrictedSwitch.isOn = allowRestricted
            log.write("restricted_switch", [("on", .bool(allowRestricted))])
        }
    }

    /// The log being written.
    public var logFileURL: URL? { log.currentFile }

    // MARK: Internals

    public let log: SessionLog
    /// Write confirmations waiting for the user. Every waiting request is cancelled (answered
    /// "no") on disconnect and when the link is lost, so a sheet never confirms a write for a
    /// connection that is gone.
    public let confirmQueue: ConfirmQueue
    private let restrictedSwitch = RestrictedSwitch()
    private var simulator: SimulatedBike?
    private var connection: BikeConnection?
    private var seen: [String: DiscoveredDevice] = [:]
    @ObservationIgnored private var scanTask: Task<Void, Never>?
    @ObservationIgnored private var updatesTask: Task<Void, Never>?
    @ObservationIgnored private var pollTask: Task<Void, Never>?
    @ObservationIgnored private var userDisconnect = false

    /// - Parameters:
    ///   - definition: defaults to the bundled `fiido.json`.
    ///   - transport: `.simulator` never uses Bluetooth.
    ///   - logDirectory: nil keeps logs in memory only.
    public init(definition: ProtocolDefinition? = nil, transport: TransportChoice = .bluetooth,
                logDirectory: URL? = SessionLog.defaultDirectory, confirmQueue: ConfirmQueue? = nil) throws {
        self.definition = try definition ?? ProtocolLoader.bundled()
        transportChoice = transport
        log = SessionLog(directory: logDirectory)
        self.confirmQueue = confirmQueue ?? ConfirmQueue()
    }

    /// Device list limits: at most ``maxDevices`` entries; entries not seen for
    /// ``deviceMaxAge`` are dropped.
    public var maxDevices = 200
    public var deviceMaxAge: TimeInterval = 60

    /// The simulated bike, when ``transportChoice`` is `.simulator` (for demo controls).
    public var simulatedBike: SimulatedBike? {
        if transportChoice == .simulator, simulator == nil { simulator = SimulatedBike(definition: definition) }
        return simulator
    }

    private var transport: any BLETransport {
        switch transportChoice {
        case .bluetooth: return CoreBluetoothTransport.shared
        case .simulator: return simulatedBike!
        }
    }

    /// Switch between Bluetooth and the simulator (disconnects first).
    public func setTransport(_ choice: TransportChoice) async {
        guard choice != transportChoice else { return }
        await disconnect()
        stopScan()
        transportChoice = choice
        seen = [:]
        refreshDevices()
    }

    // MARK: Protocol

    /// Replaces the protocol definition with a user-chosen `.json` or `.yaml` file.
    /// Refused while connected. The built-in deny lists always stay in force.
    /// Loading (and YAML conversion, up to 10 s) runs off the main actor.
    public func reloadProtocol(from url: URL) async throws {
        guard connection == nil else { throw FiidoError.alreadyConnected }
        let def = try await Task.detached(priority: .userInitiated) { try ProtocolLoader.load(contentsOf: url) }.value
        guard connection == nil else { throw FiidoError.alreadyConnected }
        definition = def
        simulator = nil
        log.write("protocol_reloaded", [("source", .string(url.path)), ("version", .string(def.version)),
                                        ("warnings", .array(def.warnings.map { .string($0) }))])
    }

    /// True while the protocol is the `fiido.json` bundled with the app. After
    /// ``reloadProtocol(from:)`` it is false and the GUI shows a "custom protocol" warning.
    /// The built-in ``SafetyFloors`` hold either way.
    public var isBundledProtocol: Bool { definition.isBundled }

    /// Documented commands the GUI may list (closed ones are excluded).
    public var commands: [CommandDefinition] { definition.commands.filter { !$0.isClosed } }

    public func availability(of c: CommandDefinition) -> CommandAvailability {
        let p = SafetyPolicy(definition)
        do {
            try p.checkCommand(c, allowRestricted: true)
        } catch {
            return .closed(error.errorDescription ?? "closed")
        }
        if let why = p.restrictionReason(of: c), !allowRestricted { return .needsRestrictedSwitch(why) }
        return .available
    }

    // MARK: Scanning

    /// Scans for devices; Fiido first, then by RSSI. Results land in ``devices``.
    public func startScan() {
        stopScan()
        // A new search clears an earlier connect failure.
        if case .failed = connectionState { connectionState = .disconnected }
        isScanning = true
        let t = transport
        let services = scanFilter.advertisedServiceOnly ? definition.device.advertisedService.map { [$0] } : nil
        scanTask = Task { [weak self] in
            do {
                let st = try await t.waitUntilReady()
                // Stop (or a newer scan) while waiting: leave the newer scan alone.
                guard !Task.isCancelled else { return }
                self?.bluetoothState = st
            } catch let FiidoError.bluetoothNotReady(st) {
                guard !Task.isCancelled else { return }
                // Known adapter states are shown with their fix on the Connect screen.
                self?.bluetoothState = st
                self?.isScanning = false
                return
            } catch {
                guard !Task.isCancelled else { return }
                self?.bluetoothState = .unknown
                self?.lastError = (error as? LocalizedError)?.errorDescription ?? "\(error)"
                self?.isScanning = false
                return
            }
            for await d in t.scan(services: services) {
                guard let self else { break }
                self.saw(d)
            }
        }
    }

    public func stopScan() {
        scanTask?.cancel()
        scanTask = nil
        isScanning = false
    }

    private func saw(_ d: DiscoveredDevice) {
        var d = d
        d.isFiido = definition.matchesDevice(name: d.name, advertisedServices: d.advertisedServices)
        let first = seen[d.id] == nil
        seen[d.id] = d
        pruneSeen(now: d.lastSeen)
        // Other people's devices (phones, watches, headphones) are not logged.
        if first, d.isFiido || connection != nil {
            var rec: [(String, JSONValue)] = [("address", .string(d.id)), ("name", d.name.map { .string($0) } ?? .null), ("rssi", .int(d.rssi))]
            rec.append(("services", .array(d.advertisedServices.map { .string($0) })))
            rec.append(("manufacturer", d.manufacturerData.map { .string(Hex.string($0)) } ?? .null))
            log.write("adv", rec)
        }
        refreshDevices()
    }

    /// Feeds an advertisement as if the scan had seen it (tests).
    func ingestForTesting(_ d: DiscoveredDevice) { saw(d) }

    /// Ages out devices not seen for ``deviceMaxAge`` and keeps at most ``maxDevices``
    /// (Fiido devices and the connected one first, then the most recently seen).
    func pruneSeen(now: Date = Date()) {
        let keepID = connectedDevice?.id
        seen = seen.filter { $0.key == keepID || now.timeIntervalSince($0.value.lastSeen) <= deviceMaxAge }
        guard seen.count > maxDevices else { return }
        let ordered = seen.values.sorted { a, b in
            let ak = a.id == keepID || a.isFiido, bk = b.id == keepID || b.isFiido
            return ak != bk ? ak : a.lastSeen > b.lastSeen
        }
        seen = Dictionary(uniqueKeysWithValues: ordered.prefix(maxDevices).map { ($0.id, $0) })
    }

    private func refreshDevices() {
        devices = seen.values
            .filter { (!scanFilter.fiidoOnly || $0.isFiido) && $0.rssi >= scanFilter.minimumRSSI }
            .sorted { a, b in a.isFiido != b.isFiido ? a.isFiido : a.rssi > b.rssi }
    }

    // MARK: Connection

    /// Connects (stopping the scan), subscribes, then starts polling. Starts a new log file.
    public func connect(_ device: DiscoveredDevice) async {
        // A user connect supersedes any automatic reconnect still waiting to run.
        reconnectTask?.cancel()
        reconnectTask = nil
        await performConnect(device)
    }

    private func performConnect(_ device: DiscoveredDevice) async {
        guard connection == nil else {
            lastError = FiidoError.alreadyConnected.errorDescription
            return
        }
        stopScan()
        userDisconnect = false
        connectionState = .connecting(device.name ?? device.id)
        log.startSession(kind: transportChoice == .simulator ? "sim" : "app")
        let c = BikeConnection(transport: transport, definition: definition, log: log, restricted: restrictedSwitch)
        restrictedSwitch.isOn = allowRestricted
        connection = c
        let updates = await c.updates()
        do {
            try await c.connect(deviceID: device.id, name: device.name)
        } catch {
            await c.endUpdates()
            // Cancelled by disconnect(), or superseded by a newer attempt: not a failure.
            guard connection === c, !userDisconnect else { return }
            connection = nil
            connectionState = .failed((error as? LocalizedError)?.errorDescription ?? "\(error)")
            lastError = (error as? LocalizedError)?.errorDescription ?? "\(error)"
            return
        }
        guard connection === c, !Task.isCancelled else {
            // disconnect() ran while connecting.
            await c.disconnect()
            await c.endUpdates()
            return
        }
        connectedDevice = device
        snapshot.clear()
        connectionState = .connected(device.name ?? device.id)
        gattServices = await c.services
        updatesTask?.cancel()
        updatesTask = Task { [weak self] in
            // One consumer per connection; it ends when this connection's stream finishes
            // (link down, disconnect) and ignores events once another connection is current.
            for await u in updates {
                guard let self, self.connection === c else { break }
                self.apply(u, from: c)
            }
        }
        startPolling()
    }

    /// Connects to the simulated bike (switches the transport to `.simulator`).
    public func connectSimulator() async {
        await setTransport(.simulator)
        guard let sim = simulatedBike else { return }
        let d = DiscoveredDevice(id: sim.deviceID, name: definition.mock?.name ?? "Fiido_T2", rssi: -55,
                                 advertisedServices: definition.device.advertisedService.map { [$0] } ?? [], manufacturerData: nil, isFiido: true)
        await connect(d)
    }

    public func disconnect() async {
        userDisconnect = true
        reconnectTask?.cancel()
        reconnectTask = nil
        stopPolling()
        updatesTask?.cancel()
        updatesTask = nil
        let c = connection
        connection = nil
        confirmQueue.cancelAll()
        if let c {
            await c.disconnect()
            await c.endUpdates()
        }
        connectionState = .disconnected
        lastDevice = connectedDevice ?? lastDevice
        connectedDevice = nil
    }

    /// Disconnect and connect again to the same device.
    public func reconnect() async {
        guard let d = connectedDevice ?? lastDevice else { return }
        await disconnect()
        await connect(d)
    }

    @ObservationIgnored private var lastDevice: DiscoveredDevice?
    @ObservationIgnored private var reconnectTask: Task<Void, Never>?

    private func apply(_ u: ConnectionUpdate, from c: BikeConnection) {
        guard connection === c else { return }
        switch u {
        case let .frame(f):
            recentFrames.append(f)
            if recentFrames.count > recentFrameLimit { recentFrames.removeFirst(recentFrames.count - recentFrameLimit) }
            if !f.registers.isEmpty {
                snapshot.apply(f.registers, at: f.receivedAt)
                history.append(f.registers, at: f.receivedAt)
            }
            Task { [weak self] in
                let l = await c.latency
                if self?.connection === c { self?.latency = l }
            }
        case let .disconnected(error):
            let device = connectedDevice
            lastDevice = device
            stopPolling()
            connection = nil
            connectedDevice = nil
            connectionState = .disconnected
            updatesTask = nil
            confirmQueue.cancelAll()
            Task { await c.endUpdates() }
            guard !userDisconnect, autoReconnect, let device else {
                if let error { lastError = error }
                return
            }
            reconnectTask?.cancel()
            reconnectTask = Task { [weak self] in
                for attempt in 1 ... 3 {
                    guard let self, !Task.isCancelled, !self.userDisconnect else { return }
                    self.connectionState = .reconnecting(attempt: attempt)
                    try? await Task.sleep(for: .seconds(Double(attempt) * 2))
                    guard !Task.isCancelled, !self.userDisconnect, self.connection == nil else { return }
                    await self.performConnect(device)
                    if self.connectionState.isConnected { return }
                }
                if let self, !Task.isCancelled, !self.connectionState.isConnected {
                    self.connectionState = .failed(error ?? "link lost")
                }
            }
        }
    }

    // MARK: Polling

    public func startPolling() {
        stopPolling()
        guard let c = connection else { return }
        let cfg = pollerConfiguration
        let onConnect = definition.commands.filter { $0.isQuery && !$0.isClosed && !cfg.pollCommands.contains($0.name) }.map(\.name)
        let poller = Poller(connection: c, config: cfg, onConnectQueries: onConnect,
                            onSweep: { [weak self] r in await self?.sweepFinished(r) },
                            onError: { [weak self] e in await self?.pollError(e) })
        isPolling = true
        pollTask = Task { [weak self] in
            await poller.run()
            self?.isPolling = false
        }
    }

    public func stopPolling() {
        pollTask?.cancel()
        pollTask = nil
        isPolling = false
    }

    private func sweepFinished(_ r: SweepResult) {
        lastSweep = r
        snapshot.apply(r.registers, at: Date())
    }

    private func pollError(_ e: Error) {
        lastError = (e as? LocalizedError)?.errorDescription ?? "\(e)"
    }

    // MARK: Requests

    private func requireConnection() throws -> BikeConnection {
        guard let c = connection else { throw FiidoError.notConnected }
        return c
    }

    /// Runs a documented query (e.g. `read_motor`).
    public func query(_ name: String) async throws -> RegisterRead {
        let c = try requireConnection()
        let r = try await c.query(name)
        latency = await c.latency
        return r
    }

    /// Reads bytes with the documented read frame.
    public func read(address: Int, count: Int) async throws -> RegisterRead {
        try await requireConnection().read(address: address, count: count)
    }

    /// Full 0x00-0xFF sweep (the poller keeps running; requests interleave safely).
    public func sweep(from start: Int = 0, to end: Int = 0xFF) async throws -> SweepResult {
        let c = try requireConnection()
        sweepProgress = 0
        defer { sweepProgress = nil }
        let r = try await c.sweep(from: start, to: end, block: pollerConfiguration.sweepBlock) { [weak self] p in
            Task { @MainActor in if self?.sweepProgress != nil { self?.sweepProgress = p } }
        }
        sweepFinished(r)
        return r
    }

    /// Sends a documented command: before-read, `confirm(plan)`, write, read-back.
    /// The report is appended to ``commandHistory``.
    @discardableResult
    public func send(_ command: String, arguments: [String: CommandArgument] = [:], confirm: @escaping ConfirmHandler) async throws -> CommandReport {
        let r = try await requireConnection().send(command, arguments: arguments, confirm: confirm)
        commandHistory.append(r)
        return r
    }

    /// Raw register write (power users). See ``BikeConnection/writeRegister(address:bytes:frameType:confirm:)``.
    @discardableResult
    public func writeRegister(address: Int, bytes: [UInt8], confirm: @escaping ConfirmHandler) async throws -> CommandReport {
        let r = try await requireConnection().writeRegister(address: address, bytes: bytes, confirm: confirm)
        commandHistory.append(r)
        return r
    }

    /// Reads every readable, non-closed characteristic. Result in ``gattServices``.
    public func exploreGATT() async {
        guard let c = connection else { return }
        gattServices = await c.exploreGATT()
    }

    // MARK: Logging

    /// Dismisses the error banner (``lastError``). Read-only convenience for the GUI.
    public func clearError() { lastError = nil }

    /// Adds a `mark` event ("pressed the horn now") for `fiidoscan analyze`.
    public func mark(_ label: String) { log.mark(label) }

    public func exportJSONL(to url: URL) throws { try SessionLog.exportJSONL(log.sessionFiles, to: url) }
    public func exportCSV(to url: URL) throws { try SessionLog.exportCSV(log.sessionFiles, definition: definition, to: url) }
}
