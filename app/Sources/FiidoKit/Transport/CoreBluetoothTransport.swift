@preconcurrency import CoreBluetooth
import Foundation

/// The real BLE stack: a CoreBluetooth central wrapped for Swift concurrency.
///
/// - There is exactly one instance (``shared``), so the app only ever has one
///   `CBCentralManager`, and it holds at most one connection.
/// - All CoreBluetooth state lives on a private serial queue; the class is `@unchecked
///   Sendable` because every mutable property is touched only on that queue.
/// - It refuses, on its own, writes and CCCD writes (subscriptions) to the built-in
///   DFU/OTA deny lists (``SafetyPolicy/builtIn``). ``BikeConnection`` applies the full
///   policy (YAML lists, documented characteristics only) before it gets here.
/// - Descriptors are not discovered or read.
public final class CoreBluetoothTransport: NSObject, BLETransport, @unchecked Sendable {
    /// The one central. Creating it may show the Bluetooth permission prompt.
    public static let shared = CoreBluetoothTransport()

    private let queue = DispatchQueue(label: "org.openfiido.corebluetooth")
    private var central: CBCentralManager?
    private var state: BluetoothState = .unknown
    private var readyWaiters: [UUID: CheckedContinuation<BluetoothState, Error>] = [:]
    /// Bumped on every connect: delayed clean-ups for an old link check it and do nothing
    /// once a newer link exists.
    private var linkGeneration = 0
    private var scanContinuation: AsyncStream<DiscoveredDevice>.Continuation?
    private var scanFilter: [CBUUID]?
    private var seen: [UUID: CBPeripheral] = [:]
    private var peripheral: CBPeripheral?
    private var connectContinuation: CheckedContinuation<[GATTService], Error>?
    private var pendingCharacteristicDiscovery = 0
    private var linkContinuation: AsyncStream<LinkEvent>.Continuation?
    private var notifyWaiters: [String: CheckedContinuation<Void, Error>] = [:]
    private var writeWaiters: [String: [CheckedContinuation<Void, Error>]] = [:]
    /// GATT read waiters per characteristic, oldest first, each with its own id so a timeout
    /// removes only itself.
    private var readWaiters: [String: [(id: UUID, continuation: CheckedContinuation<[UInt8], Error>)]] = [:]
    private var disconnectWaiters: [CheckedContinuation<Void, Never>] = []
    private let policy = SafetyPolicy.builtIn

    override private init() {
        super.init()
        queue.sync { central = CBCentralManager(delegate: self, queue: queue) }
    }

    // MARK: BLETransport

    public func waitUntilReady() async throws -> BluetoothState {
        try await withCheckedThrowingContinuation { (c: CheckedContinuation<BluetoothState, Error>) in
            queue.async {
                switch self.state {
                case .poweredOn: c.resume(returning: .poweredOn)
                case .unauthorized, .unsupported, .poweredOff: c.resume(throwing: FiidoError.bluetoothNotReady(self.state))
                case .unknown, .resetting:
                    let id = UUID()
                    self.readyWaiters[id] = c
                    self.queue.asyncAfter(deadline: .now() + 10) {
                        self.readyWaiters.removeValue(forKey: id)?
                            .resume(throwing: FiidoError.bluetoothUnavailable("no response from the Bluetooth stack"))
                    }
                }
            }
        }
    }

    public func scan(services: [String]?) -> AsyncStream<DiscoveredDevice> {
        AsyncStream { cont in
            queue.async {
                self.scanContinuation?.finish()
                self.scanContinuation = cont
                self.scanFilter = services?.map { CBUUID(string: $0) }
                if self.state == .poweredOn {
                    self.central?.scanForPeripherals(withServices: self.scanFilter, options: [CBCentralManagerScanOptionAllowDuplicatesKey: true])
                }
            }
            cont.onTermination = { _ in
                self.queue.async {
                    self.central?.stopScan()
                    self.scanContinuation = nil
                }
            }
        }
    }

    public func stopScan() async {
        queue.async {
            self.central?.stopScan()
            self.scanContinuation?.finish()
            self.scanContinuation = nil
        }
    }

    public func connect(deviceID: String) async throws -> (services: [GATTService], events: AsyncStream<LinkEvent>) {
        let (stream, cont) = AsyncStream<LinkEvent>.makeStream()
        let services: [GATTService] = try await withCheckedThrowingContinuation { (c: CheckedContinuation<[GATTService], Error>) in
            queue.async {
                guard self.peripheral == nil, self.connectContinuation == nil else {
                    c.resume(throwing: FiidoError.alreadyConnected)
                    return
                }
                guard let central = self.central, self.state == .poweredOn else {
                    c.resume(throwing: FiidoError.bluetoothUnavailable("Bluetooth is not powered on"))
                    return
                }
                var p: CBPeripheral?
                if let uuid = UUID(uuidString: deviceID) {
                    p = self.seen[uuid] ?? central.retrievePeripherals(withIdentifiers: [uuid]).first
                }
                guard let p else {
                    c.resume(throwing: FiidoError.deviceNotFound)
                    return
                }
                p.delegate = self
                self.linkGeneration += 1
                self.peripheral = p
                self.linkContinuation = cont
                self.connectContinuation = c
                central.connect(p, options: nil)
                let target = p.identifier
                self.queue.asyncAfter(deadline: .now() + 15) {
                    if let cc = self.connectContinuation, let p = self.peripheral, p.identifier == target {
                        self.connectContinuation = nil
                        self.central?.cancelPeripheralConnection(p)
                        self.peripheral = nil
                        self.linkContinuation?.finish()
                        self.linkContinuation = nil
                        cc.resume(throwing: FiidoError.connectFailed("timed out"))
                    }
                }
            }
        }
        return (services, stream)
    }

    public func setNotify(_ enabled: Bool, characteristic: String, service: String) async throws {
        // Subscribing writes the CCCD: closed characteristics are refused here too.
        if policy.isClosed(service: service, characteristic: characteristic) {
            throw SafetyError.closedCharacteristic(BLEUUID.normalize(characteristic))
        }
        try await withCheckedThrowingContinuation { (c: CheckedContinuation<Void, Error>) in
            queue.async {
                guard let p = self.peripheral, let ch = self.find(characteristic, service) else {
                    c.resume(throwing: FiidoError.characteristicNotFound(characteristic))
                    return
                }
                guard ch.properties.contains(.notify) || ch.properties.contains(.indicate) else {
                    c.resume(throwing: SafetyError.notSubscribable(BLEUUID.normalize(characteristic)))
                    return
                }
                let key = self.key(ch)
                if enabled, !(self.readWaiters[key] ?? []).isEmpty {
                    // A value update could then be taken for the read's answer (or the reverse).
                    c.resume(throwing: FiidoError.transport("a GATT read of \(characteristic) is pending; not subscribing now"))
                    return
                }
                self.notifyWaiters[key]?.resume(throwing: FiidoError.cancelled)
                self.notifyWaiters[key] = c
                p.setNotifyValue(enabled, for: ch)
            }
        }
    }

    public func write(_ bytes: [UInt8], characteristic: String, service: String, withResponse: Bool) async throws {
        do {
            try policy.checkNotDenied(service: service, characteristic: characteristic)
        } catch {
            throw error
        }
        try await withCheckedThrowingContinuation { (c: CheckedContinuation<Void, Error>) in
            queue.async {
                guard let p = self.peripheral, let ch = self.find(characteristic, service) else {
                    c.resume(throwing: FiidoError.characteristicNotFound(characteristic))
                    return
                }
                let data = Data(bytes)
                if withResponse {
                    self.writeWaiters[self.key(ch), default: []].append(c)
                    p.writeValue(data, for: ch, type: .withResponse)
                } else {
                    p.writeValue(data, for: ch, type: .withoutResponse)
                    c.resume()
                }
            }
        }
    }

    public func read(characteristic: String, service: String) async throws -> [UInt8] {
        try await withCheckedThrowingContinuation { (c: CheckedContinuation<[UInt8], Error>) in
            queue.async {
                guard let p = self.peripheral, let ch = self.find(characteristic, service) else {
                    c.resume(throwing: FiidoError.characteristicNotFound(characteristic))
                    return
                }
                // didUpdateValueFor is used for read responses and notifications alike, so a
                // read is refused while the characteristic notifies: a notification could
                // otherwise be taken for the read's answer.
                guard !ch.isNotifying else {
                    c.resume(throwing: FiidoError.transport("\(characteristic) is notifying; GATT read refused"))
                    return
                }
                let key = self.key(ch)
                let id = UUID()
                self.readWaiters[key, default: []].append((id, c))
                p.readValue(for: ch)
                self.queue.asyncAfter(deadline: .now() + 5) {
                    guard var list = self.readWaiters[key], let i = list.firstIndex(where: { $0.id == id }) else { return }
                    let w = list.remove(at: i)
                    self.readWaiters[key] = list.isEmpty ? nil : list
                    w.continuation.resume(throwing: FiidoError.transport("read of \(characteristic) timed out"))
                }
            }
        }
    }

    public func disconnect() async {
        await withCheckedContinuation { (c: CheckedContinuation<Void, Never>) in
            queue.async {
                guard let p = self.peripheral else {
                    c.resume()
                    return
                }
                self.disconnectWaiters.append(c)
                self.central?.cancelPeripheralConnection(p)
                // Fallback if didDisconnect never comes. Only for this link: a reconnect
                // within 3 s has a new generation and is left alone.
                let generation = self.linkGeneration
                self.queue.asyncAfter(deadline: .now() + 3) {
                    guard self.linkGeneration == generation, self.peripheral === p else { return }
                    self.finishLink(error: nil)
                }
            }
        }
    }

    // MARK: Helpers (queue only)

    private func key(_ c: CBCharacteristic) -> String {
        BLEUUID.normalize(c.service?.uuid.uuidString ?? "") + "/" + BLEUUID.normalize(c.uuid.uuidString)
    }

    private func find(_ characteristic: String, _ service: String) -> CBCharacteristic? {
        let cu = BLEUUID.normalize(characteristic), su = BLEUUID.normalize(service)
        for s in peripheral?.services ?? [] where BLEUUID.normalize(s.uuid.uuidString) == su {
            if let c = s.characteristics?.first(where: { BLEUUID.normalize($0.uuid.uuidString) == cu }) { return c }
        }
        return nil
    }

    private func snapshotServices() -> [GATTService] {
        (peripheral?.services ?? []).map { s in
            let su = BLEUUID.normalize(s.uuid.uuidString)
            let chars = (s.characteristics ?? []).map { c in
                GATTCharacteristic(uuid: c.uuid.uuidString, service: su, properties: GATTProperties(rawValue: UInt16(c.properties.rawValue & 0xFF)),
                                   isClosed: policy.isClosed(service: su, characteristic: c.uuid.uuidString))
            }
            return GATTService(uuid: su, isClosed: policy.denyServices.contains(su), characteristics: chars)
        }
    }

    private func finishLink(error: String?) {
        guard peripheral != nil || linkContinuation != nil else { return }
        peripheral = nil
        linkContinuation?.yield(.disconnected(error: error))
        linkContinuation?.finish()
        linkContinuation = nil
        let err = FiidoError.disconnected
        connectContinuation?.resume(throwing: FiidoError.connectFailed(error ?? "disconnected"))
        connectContinuation = nil
        pendingCharacteristicDiscovery = 0
        for (_, c) in notifyWaiters { c.resume(throwing: err) }
        notifyWaiters.removeAll()
        for (_, l) in writeWaiters { l.forEach { $0.resume(throwing: err) } }
        writeWaiters.removeAll()
        for (_, l) in readWaiters { l.forEach { $0.continuation.resume(throwing: err) } }
        readWaiters.removeAll()
        disconnectWaiters.forEach { $0.resume() }
        disconnectWaiters.removeAll()
    }

    private static func map(_ s: CBManagerState) -> BluetoothState {
        switch s {
        case .poweredOn: return .poweredOn
        case .poweredOff: return .poweredOff
        case .unauthorized: return .unauthorized
        case .unsupported: return .unsupported
        case .resetting: return .resetting
        default: return .unknown
        }
    }
}

extension CoreBluetoothTransport: CBCentralManagerDelegate, CBPeripheralDelegate {
    public func centralManagerDidUpdateState(_ central: CBCentralManager) {
        state = Self.map(central.state)
        if state == .poweredOn {
            readyWaiters.values.forEach { $0.resume(returning: .poweredOn) }
            readyWaiters.removeAll()
            if scanContinuation != nil {
                central.scanForPeripherals(withServices: scanFilter, options: [CBCentralManagerScanOptionAllowDuplicatesKey: true])
            }
        } else if state != .unknown && state != .resetting {
            readyWaiters.values.forEach { $0.resume(throwing: FiidoError.bluetoothNotReady(state)) }
            readyWaiters.removeAll()
            finishLink(error: "Bluetooth \(state.rawValue)")
        }
    }

    public func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral,
                               advertisementData: [String: Any], rssi RSSI: NSNumber) {
        seen[peripheral.identifier] = peripheral
        let name = (advertisementData[CBAdvertisementDataLocalNameKey] as? String) ?? peripheral.name
        let uuids = (advertisementData[CBAdvertisementDataServiceUUIDsKey] as? [CBUUID] ?? []).map(\.uuidString)
        let mfr = (advertisementData[CBAdvertisementDataManufacturerDataKey] as? Data).map { [UInt8]($0) }
        scanContinuation?.yield(DiscoveredDevice(id: peripheral.identifier.uuidString, name: name, rssi: RSSI.intValue,
                                                 advertisedServices: uuids, manufacturerData: mfr))
    }

    public func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        guard peripheral === self.peripheral else { return }
        peripheral.discoverServices(nil)
    }

    public func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        guard peripheral === self.peripheral else { return }
        let c = connectContinuation
        connectContinuation = nil
        self.peripheral = nil
        linkContinuation?.finish()
        linkContinuation = nil
        c?.resume(throwing: FiidoError.connectFailed(error?.localizedDescription ?? "failed"))
    }

    public func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        guard peripheral === self.peripheral else { return }
        finishLink(error: error?.localizedDescription)
    }

    public func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        let services = peripheral.services ?? []
        if let error, connectContinuation != nil {
            connectContinuation?.resume(throwing: FiidoError.connectFailed(error.localizedDescription))
            connectContinuation = nil
            return
        }
        pendingCharacteristicDiscovery = services.count
        if services.isEmpty {
            connectContinuation?.resume(returning: [])
            connectContinuation = nil
        }
        for s in services { peripheral.discoverCharacteristics(nil, for: s) }
    }

    public func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        pendingCharacteristicDiscovery -= 1
        if pendingCharacteristicDiscovery <= 0, let c = connectContinuation {
            connectContinuation = nil
            c.resume(returning: snapshotServices())
        }
    }

    public func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        guard peripheral === self.peripheral else { return }
        let k = key(characteristic)
        let bytes = characteristic.value.map { [UInt8]($0) } ?? []
        // A notifying characteristic's updates are notifications only (reads of it are refused,
        // see read()). Otherwise the update answers the oldest pending GATT read.
        if !characteristic.isNotifying {
            guard var list = readWaiters[k], !list.isEmpty else { return }
            let w = list.removeFirst()
            readWaiters[k] = list.isEmpty ? nil : list
            if let error { w.continuation.resume(throwing: FiidoError.transport(error.localizedDescription)) } else { w.continuation.resume(returning: bytes) }
            return
        }
        guard error == nil else { return }
        linkContinuation?.yield(.notification(characteristic: BLEUUID.normalize(characteristic.uuid.uuidString), bytes: bytes))
    }

    public func peripheral(_ peripheral: CBPeripheral, didWriteValueFor characteristic: CBCharacteristic, error: Error?) {
        let k = key(characteristic)
        guard var list = writeWaiters[k], !list.isEmpty else { return }
        let w = list.removeFirst()
        writeWaiters[k] = list
        if let error { w.resume(throwing: FiidoError.transport(error.localizedDescription)) } else { w.resume() }
    }

    public func peripheral(_ peripheral: CBPeripheral, didUpdateNotificationStateFor characteristic: CBCharacteristic, error: Error?) {
        let k = key(characteristic)
        guard let w = notifyWaiters.removeValue(forKey: k) else { return }
        if let error { w.resume(throwing: FiidoError.transport(error.localizedDescription)) } else { w.resume() }
    }
}
