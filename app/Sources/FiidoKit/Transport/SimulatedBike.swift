import Foundation

/// A simulated T2 that speaks the Fd register protocol over the ``BLETransport`` interface.
///
/// - Register memory (0x00-0xFF) is seeded from the YAML `mock.register_memory.seed`
///   frames, then overlaid with every register's `t2:` reference value. Sensitive registers
///   stay zero (tests can poke values with ``setMemory(_:at:)``).
/// - Reads (`55`) are answered with an `AA` reply split into `mtu_chunk`-sized notifications.
/// - Writes (`AA`/`FF`) are applied to memory, like the bike: no ack. Light changes are
///   ignored while power is off (as on the real bike). ``ignoreWrites`` makes every write a no-op.
/// - The GATT table is the YAML `mock.services` plus a Nordic DFU service (FE59 / 8ec90003)
///   like the real T2 has. Writes or subscriptions to any deny-listed characteristic are refused
///   and recorded in ``forbiddenAttempts`` (tests assert it stays empty).
/// - Once connected, a 1 s tick advances `ride_time_s` (YAML `ticking`), and with
///   ``riding`` on it runs a ride: speed follows a slow sine, trip/odometer/max/avg follow.
public actor SimulatedBike: BLETransport {
    public nonisolated let deviceID = "simulated-fiido-t2"
    public let definition: ProtocolDefinition
    public private(set) var memory: [UInt8] = Array(repeating: 0, count: 256)
    /// Every frame written to the Fd write characteristic, in order.
    public private(set) var writtenFrames: [[UInt8]] = []
    /// Attempts to write or subscribe to a closed/undocumented characteristic. Should stay empty.
    public private(set) var forbiddenAttempts: [String] = []
    public private(set) var subscribed: Set<String> = []
    public private(set) var isConnected = false
    public var ignoreWrites = false
    /// Addresses whose reads get no reply (to test timeouts).
    public var silentAddresses: Set<Int> = []
    public var riding = false
    public var replyDelay: Duration = .milliseconds(15)
    public var tickInterval: Duration = .seconds(1)

    private var link: AsyncStream<LinkEvent>.Continuation?
    private var ticker: Task<Void, Never>?
    private var rideTime: Double = 0
    private var rideDistanceKm: Double = 0
    private var tripKm: Double?
    private var odoKm: Double?
    private let services: [GATTService]
    private var values: [String: [UInt8]] = [:]
    private let policy: SafetyPolicy
    private let channel: Channel?

    public init(definition: ProtocolDefinition) {
        self.definition = definition
        policy = SafetyPolicy(definition)
        channel = definition.primaryChannel
        var svcs: [GATTService] = []
        var vals: [String: [UInt8]] = [:]
        let pol = SafetyPolicy(definition)
        for s in definition.mock?.services ?? [] {
            let chars = s.characteristics.map { c -> GATTCharacteristic in
                if let v = c.value { vals[s.uuid + "/" + c.uuid] = v }
                return GATTCharacteristic(uuid: c.uuid, service: s.uuid, properties: GATTProperties(names: c.properties),
                                          isClosed: pol.isClosed(service: s.uuid, characteristic: c.uuid))
            }
            svcs.append(GATTService(uuid: s.uuid, isClosed: pol.denyServices.contains(s.uuid), characteristics: chars))
        }
        if svcs.isEmpty, let ch = definition.primaryChannel {
            var chars: [GATTCharacteristic] = []
            if let w = ch.write { chars.append(.init(uuid: w, service: ch.service, properties: [.write, .writeWithoutResponse], isClosed: false)) }
            if let n = ch.notify { chars.append(.init(uuid: n, service: ch.service, properties: [.notify], isClosed: false)) }
            svcs.append(GATTService(uuid: ch.service, isClosed: false, characteristics: chars))
        }
        // Device information and battery, like most BLE modules.
        let dis = BLEUUID.normalize("180a"), bas = BLEUUID.normalize("180f")
        svcs.append(GATTService(uuid: dis, isClosed: false, characteristics: [
            .init(uuid: "2a29", service: dis, properties: [.read], isClosed: false),
        ]))
        vals[dis + "/" + BLEUUID.normalize("2a29")] = Array("OpenFiido simulator".utf8)
        svcs.append(GATTService(uuid: bas, isClosed: false, characteristics: [
            .init(uuid: "2a19", service: bas, properties: [.read, .notify], isClosed: false),
        ]))
        vals[bas + "/" + BLEUUID.normalize("2a19")] = [90]
        // Nordic Secure DFU (buttonless), as on the real T2.
        let dfu = BLEUUID.normalize("fe59")
        svcs.append(GATTService(uuid: dfu, isClosed: true, characteristics: [
            .init(uuid: "8ec90003-f315-4f60-9fb8-838830daea50", service: dfu, properties: [.write, .indicate], isClosed: true),
        ]))
        services = svcs
        values = vals
        memory = Self.seedMemory(definition)
    }

    static func seedMemory(_ def: ProtocolDefinition) -> [UInt8] {
        var mem = [UInt8](repeating: 0, count: 256)
        for f in def.mock?.seedFrames ?? [] {
            guard let fr = try? def.framing.decode(f), fr.type == def.registerSpace.replyType else { continue }
            for (i, b) in fr.payload.enumerated() where Int(fr.address) + i < 256 { mem[Int(fr.address) + i] = b }
        }
        for r in def.registers {
            guard let b = r.t2Bytes, !r.isSensitive else { continue }
            for (i, v) in b.enumerated() where r.address + i < 256 { mem[r.address + i] = v }
        }
        for a in def.sensitiveAddresses where a < 256 { mem[a] = 0 }
        return mem
    }

    // MARK: Test and demo controls

    public func setMemory(_ bytes: [UInt8], at address: Int) {
        for (i, b) in bytes.enumerated() where address + i < 256 { memory[address + i] = b }
        tripKm = nil
        odoKm = nil
    }

    /// Delivers `bytes` as one notification chunk on the notify characteristic, as if the bike
    /// had sent it (tests: split frames, stray replies). Nothing if not subscribed.
    public func injectNotification(_ bytes: [UInt8]) {
        guard let notify = definition.mock?.notify ?? channel?.notify, subscribed.contains(notify), let link else { return }
        link.yield(.notification(characteristic: notify, bytes: bytes))
    }

    public func setRiding(_ on: Bool) { riding = on }
    public func setIgnoreWrites(_ on: Bool) { ignoreWrites = on }
    public func setSilent(_ addresses: Set<Int>) { silentAddresses = addresses }
    public func setReplyDelay(_ d: Duration) { replyDelay = d }

    /// Drop the link as if the bike went out of range.
    public func simulateDisconnect() {
        guard isConnected else { return }
        teardown(error: "simulated link loss")
    }

    /// Advance the simulation by one tick (the ticker calls this every ``tickInterval``).
    public func tick(seconds dt: Double = 1) {
        for a in definition.mock?.ticking ?? [] where a + 1 < 256 {
            let v = (UInt16(memory[a]) << 8 | UInt16(memory[a + 1])) &+ 1
            memory[a] = UInt8(v >> 8)
            memory[a + 1] = UInt8(v & 0xFF)
        }
        guard riding else {
            put("speed_kmh", 0)
            return
        }
        rideTime += dt
        let speed = max(0, 18 + 7 * sin(rideTime / 20))
        put("speed_kmh", speed)
        rideDistanceKm += speed * dt / 3600
        // Keep exact distances here; the registers only hold 0.1 km.
        if tripKm == nil { tripKm = value("trip_km") ?? 0 }
        if odoKm == nil { odoKm = value("odometer_km") ?? 0 }
        tripKm! += speed * dt / 3600
        odoKm! += speed * dt / 3600
        put("trip_km", tripKm!)
        put("odometer_km", odoKm!)
        if let r = definition.register(named: "max_speed_kmh"), let v = r.decode(Array(memory[r.byteRange]))?.doubleValue, speed > v {
            put("max_speed_kmh", speed)
        }
        put("avg_speed_kmh", rideDistanceKm / (rideTime / 3600))
    }

    private func value(_ name: String) -> Double? {
        guard let r = definition.register(named: name) else { return nil }
        return r.decode(Array(memory[r.byteRange]))?.doubleValue
    }

    private func put(_ name: String, _ value: Double) {
        guard let r = definition.register(named: name), !r.isSensitive, let b = r.encode(.double(value)) else { return }
        for (i, v) in b.enumerated() where r.address + i < 256 { memory[r.address + i] = v }
    }

    // MARK: BLETransport

    public func waitUntilReady() async throws -> BluetoothState { .poweredOn }

    public nonisolated func scan(services: [String]?) -> AsyncStream<DiscoveredDevice> {
        let def = definition
        let id = deviceID
        return AsyncStream { cont in
            let task = Task {
                var n = 0
                while !Task.isCancelled {
                    let jitter = [0, -3, 2, -1, 4, -2][n % 6]
                    let adv = def.device.advertisedService.map { [$0] } ?? []
                    let bike = DiscoveredDevice(id: id, name: def.mock?.name ?? "Fiido_T2", rssi: -58 + jitter,
                                                advertisedServices: adv, manufacturerData: def.device.manufacturerID.map { [UInt8($0 & 0xFF), UInt8($0 >> 8)] })
                    let other = DiscoveredDevice(id: "simulated-other", name: "Headphones", rssi: -81 + jitter, advertisedServices: [], manufacturerData: nil)
                    let filter = services?.map(BLEUUID.normalize)
                    for d in [bike, other] where filter == nil || !Set(filter!).isDisjoint(with: d.advertisedServices) {
                        cont.yield(d)
                    }
                    n += 1
                    try? await Task.sleep(for: .milliseconds(300))
                }
                cont.finish()
            }
            cont.onTermination = { _ in task.cancel() }
        }
    }

    public func stopScan() async {}

    public func connect(deviceID: String) async throws -> (services: [GATTService], events: AsyncStream<LinkEvent>) {
        guard !isConnected else { throw FiidoError.alreadyConnected }
        guard deviceID == self.deviceID else { throw FiidoError.connectFailed("the simulated bike is \(self.deviceID)") }
        let (stream, cont) = AsyncStream<LinkEvent>.makeStream()
        link = cont
        isConnected = true
        subscribed = []
        let interval = tickInterval
        ticker = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(for: interval)
                guard !Task.isCancelled else { break }
                await self?.tick()
            }
        }
        return (services, stream)
    }

    public func setNotify(_ enabled: Bool, characteristic: String, service: String) async throws {
        let c = BLEUUID.normalize(characteristic), s = BLEUUID.normalize(service)
        guard isConnected else { throw FiidoError.notConnected }
        if policy.isClosed(service: s, characteristic: c) {
            forbiddenAttempts.append("subscribe \(c)")
            throw SafetyError.closedCharacteristic(c)
        }
        guard let ch = findChar(c, s) else { throw FiidoError.characteristicNotFound(c) }
        guard ch.properties.contains(.notify) || ch.properties.contains(.indicate) else { throw SafetyError.notSubscribable(c) }
        if enabled { subscribed.insert(c) } else { subscribed.remove(c) }
    }

    public func write(_ bytes: [UInt8], characteristic: String, service: String, withResponse: Bool) async throws {
        let c = BLEUUID.normalize(characteristic), s = BLEUUID.normalize(service)
        guard isConnected else { throw FiidoError.notConnected }
        do {
            try policy.checkWrite(service: s, characteristic: c)
        } catch {
            forbiddenAttempts.append("write \(c) \(Hex.string(bytes))")
            throw error
        }
        guard findChar(c, s) != nil else { throw FiidoError.characteristicNotFound(c) }
        writtenFrames.append(bytes)
        handleFrame(bytes)
    }

    public func read(characteristic: String, service: String) async throws -> [UInt8] {
        let c = BLEUUID.normalize(characteristic), s = BLEUUID.normalize(service)
        guard isConnected else { throw FiidoError.notConnected }
        guard let ch = findChar(c, s), ch.properties.contains(.read) else { throw FiidoError.transport("not readable") }
        return values[s + "/" + c] ?? []
    }

    public func disconnect() async {
        guard isConnected else { return }
        teardown(error: nil)
    }

    // MARK: Internals

    private func teardown(error: String?) {
        isConnected = false
        ticker?.cancel()
        ticker = nil
        subscribed = []
        link?.yield(.disconnected(error: error))
        link?.finish()
        link = nil
    }

    private func findChar(_ c: String, _ s: String) -> GATTCharacteristic? {
        services.first { $0.uuid == s }?.characteristics.first { $0.uuid == c }
    }

    private func handleFrame(_ bytes: [UInt8]) {
        guard let f = try? definition.framing.decode(bytes), f.checksumOK else { return }
        let rs = definition.registerSpace
        if f.type == rs.readType {
            let a = Int(f.address), n = Int(f.count)
            guard n >= 1, a + n <= 256, !silentAddresses.contains(a) else { return }
            let reply = definition.framing.encode(type: rs.replyType, count: UInt8(n), address: f.address, payload: Array(memory[a ..< a + n]))
            sendNotification(reply)
        } else if rs.writeTypes.contains(f.type) {
            guard !ignoreWrites else { return }
            let sens = definition.sensitiveAddresses
            for (i, b) in f.payload.enumerated() {
                let a = Int(f.address) + i
                guard a < 256, !sens.contains(a) else { continue }
                var v = b
                if let st = definition.register(named: "state"), a == st.address {
                    // Lights do not change while the bike is off.
                    let powerBit = st.bits.first { $0.name == "power_on" }.map { UInt8(1 << $0.bit) } ?? 0x80
                    let lightBit = st.bits.first { $0.name == "headlight" }.map { UInt8(1 << $0.bit) } ?? 0x08
                    if memory[a] & powerBit == 0, v & powerBit == 0 {
                        v = (v & ~lightBit) | (memory[a] & lightBit)
                    }
                }
                memory[a] = v
            }
        }
    }

    private func sendNotification(_ frame: [UInt8]) {
        guard let notify = definition.mock?.notify ?? channel?.notify, subscribed.contains(notify), let link else { return }
        let size = max(1, definition.mock?.chunkSize ?? 20)
        let chunks = stride(from: 0, to: frame.count, by: size).map { Array(frame[$0 ..< min($0 + size, frame.count)]) }
        let delay = replyDelay
        Task {
            try? await Task.sleep(for: delay)
            for c in chunks { link.yield(.notification(characteristic: notify, bytes: c)) }
        }
    }
}
