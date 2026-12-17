import Foundation

/// One connection to a bike: link management plus the request/response engine.
///
/// - **Serialised**: one register request is outstanding at a time. Reads, queries and the
///   read/write/read-back steps of a command take an internal FIFO lock, so the poller and a
///   user command never interleave on the wire.
/// - **Matching**: a read `46 64 55 n addr` is answered by the first `AA` frame with the same
///   address (and a good checksum). No reply within ``readTimeout`` → ``FiidoError/timeout(address:)``.
/// - **Safety**: every write and subscription passes ``SafetyPolicy`` first; writes only go to
///   the documented write characteristic. See `ARCHITECTURE.md` → Safety gates.
/// - **Logging**: everything goes to the ``SessionLog`` in the scanner's format.
public actor BikeConnection {
    public nonisolated let transport: any BLETransport
    public let definition: ProtocolDefinition
    public nonisolated let policy: SafetyPolicy
    public nonisolated let log: SessionLog
    public nonisolated let restricted: RestrictedSwitch

    /// Default read timeout (the scanner uses 1 s).
    public var readTimeout: Duration = .seconds(1)
    /// Wait between a write and its read-back (the scanner uses 0.3 s).
    public var settleTime: Duration = .milliseconds(300)
    /// Pause between sweep blocks.
    public var sweepDelay: Duration = .milliseconds(100)

    public private(set) var isConnected = false
    public private(set) var deviceID: String?
    public private(set) var deviceName: String?
    public private(set) var services: [GATTService] = []
    public private(set) var channel: Channel?
    public private(set) var latency = LatencyStats()
    /// Last value of every byte seen in a reply (sensitive addresses never stored).
    public private(set) var memory: [Int: UInt8] = [:]

    private var reassemblers: [String: FrameReassembler] = [:]
    private var pump: Task<Void, Never>?
    private var subscribers: [UUID: AsyncStream<ConnectionUpdate>.Continuation] = [:]

    private struct Pending {
        let id: Int
        let address: Int
        let count: Int
        let started: ContinuousClock.Instant
        let continuation: CheckedContinuation<RegisterRead, Error>
    }

    private var pending: Pending?
    /// Reads that timed out, as (address, count, until). The first matching reply before
    /// `until` is taken to be the late reply to that read and satisfies nothing, so it cannot
    /// answer the next request.
    private var timedOut: [(address: Int, count: Int, until: ContinuousClock.Instant)] = []
    /// How long a timed-out read's late reply is watched for.
    public var lateReplyWindow: Duration = .seconds(1)
    private var nextID = 1
    private var busy = false
    private var waiters: [CheckedContinuation<Void, Never>] = []

    public init(transport: any BLETransport, definition: ProtocolDefinition, log: SessionLog, restricted: RestrictedSwitch = RestrictedSwitch()) {
        self.transport = transport
        self.definition = definition
        self.policy = SafetyPolicy(definition)
        self.log = log
        self.restricted = restricted
    }

    public func setTiming(readTimeout: Duration? = nil, settleTime: Duration? = nil, sweepDelay: Duration? = nil) {
        if let readTimeout { self.readTimeout = readTimeout }
        if let settleTime { self.settleTime = settleTime }
        if let sweepDelay { self.sweepDelay = sweepDelay }
    }

    // MARK: Updates

    /// A new stream of frames and link events. Any number of consumers; each gets every event.
    public func updates() -> AsyncStream<ConnectionUpdate> {
        let (stream, cont) = AsyncStream<ConnectionUpdate>.makeStream(bufferingPolicy: .bufferingNewest(512))
        let id = UUID()
        subscribers[id] = cont
        cont.onTermination = { [weak self] _ in
            Task { await self?.removeSubscriber(id) }
        }
        return stream
    }

    private func removeSubscriber(_ id: UUID) { subscribers[id] = nil }

    /// Finishes every ``updates()`` stream (their consumers' loops end). Called when the
    /// link goes down and by ``FiidoSession`` when a connection is dropped, so nothing from
    /// an old connection leaks into the next one.
    public func endUpdates() {
        let subs = subscribers
        subscribers = [:]
        for c in subs.values { c.finish() }
    }

    private func broadcast(_ u: ConnectionUpdate) {
        for c in subscribers.values { c.yield(u) }
    }

    // MARK: Connect

    /// Connects, discovers, logs the GATT table and subscribes to the documented notify
    /// characteristics only. Throws ``FiidoError/channelMissing`` (and disconnects) when the
    /// documented Fd channel is not there.
    public func connect(deviceID: String, name: String?) async throws {
        guard !isConnected else { throw FiidoError.alreadyConnected }
        let (svcs, events) = try await transport.connect(deviceID: deviceID)
        isConnected = true
        self.deviceID = deviceID
        deviceName = name
        services = svcs
        reassemblers = [:]
        memory = [:]
        log.write("connected", [("address", .string(deviceID)), ("name", name.map { .string($0) } ?? .null)])
        log.write("gatt", [("services", .array(svcs.map(Self.gattJSON)))])

        pump = Task { [weak self] in
            for await e in events { await self?.handle(e) }
        }

        let present = Set(svcs.flatMap { s in s.characteristics.map { s.uuid + "/" + $0.uuid } })
        channel = definition.allChannels.first { ch in
            guard let w = ch.write, let n = ch.notify else { return false }
            return present.contains(ch.service + "/" + w) && present.contains(ch.service + "/" + n)
        }
        guard channel != nil else {
            await disconnect()
            throw FiidoError.channelMissing
        }

        for s in svcs {
            for c in s.characteristics where c.properties.contains(.notify) || c.properties.contains(.indicate) {
                do {
                    try policy.checkSubscribe(service: s.uuid, characteristic: c.uuid)
                } catch {
                    let reason: String
                    switch error {
                    case .closedService, .closedCharacteristic: reason = "closed service"
                    default: reason = "not documented"
                    }
                    log.write("subscribe_skipped", [("char", .string(c.uuid)), ("reason", .string(reason))])
                    continue
                }
                do {
                    try await transport.setNotify(true, characteristic: c.uuid, service: s.uuid)
                    log.write("subscribe", [("char", .string(c.uuid))])
                } catch {
                    log.write("subscribe_failed", [("char", .string(c.uuid)), ("error", .string("\(error)"))])
                }
            }
        }
    }

    public func disconnect() async {
        guard isConnected else { return }
        await transport.disconnect()
        linkDown(error: nil)
    }

    private func linkDown(error: String?) {
        guard isConnected else { return }
        isConnected = false
        channel = nil
        pump?.cancel()
        pump = nil
        if let p = pending {
            pending = nil
            p.continuation.resume(throwing: FiidoError.disconnected)
        }
        var rec: [(String, JSONValue)] = []
        if let error { rec.append(("error", .string(error))) }
        log.write("disconnected", rec)
        broadcast(.disconnected(error: error))
        endUpdates()
    }

    static func gattJSON(_ s: GATTService) -> JSONValue {
        .object([
            ("uuid", .string(s.uuid)),
            ("description", .string(s.isClosed ? "closed" : "")),
            ("characteristics", .array(s.characteristics.map { c in
                .object([
                    ("uuid", .string(c.uuid)),
                    ("properties", .array(c.properties.names.map { .string($0) })),
                    ("descriptors", .array([])),
                ])
            })),
        ])
    }

    // MARK: Incoming

    private func handle(_ e: LinkEvent) {
        switch e {
        case let .disconnected(error):
            linkDown(error: error ?? "link lost")
        case let .notification(char, bytes):
            let framed = Set(definition.allChannels.compactMap(\.notify))
            guard framed.contains(char) else {
                // Only documented notify characteristics are subscribed; anything else is logged
                // by size only.
                log.write("rx_unframed", [("char", .string(char)), ("size", .int(bytes.count))])
                return
            }
            var r = reassemblers[char] ?? FrameReassembler(codec: definition.framing)
            let out = r.ingest(bytes)
            reassemblers[char] = r
            // Size only, like the scanner's link.py: a chunk can hold part of a sensitive
            // register and the checksum that gives it back.
            log.write("rx_chunk", [("char", .string(char)), ("size", .int(out.chunkSize))])
            for d in out.dropped {
                log.write("rx_dropped", [("char", .string(char)), ("size", .int(d))])
            }
            for f in out.frames { deliver(f, char: char) }
        }
    }

    private func deliver(_ raw: FiidoFrame, char: String) {
        let red = definition.redact(raw)
        let rs = definition.registerSpace
        var regs: [DecodedRegister] = []
        if raw.checksumOK, raw.type == rs.replyType {
            regs = definition.decodeRegisters(start: Int(raw.address), data: raw.payload)
            let sens = definition.sensitiveAddresses
            for (i, b) in raw.payload.enumerated() {
                let a = Int(raw.address) + i
                if a < 256, !sens.contains(a) { memory[a] = b }
            }
        }
        var rec: [(String, JSONValue)] = [("char", .string(char)), ("hex", .string(red.hex))]
        rec.append(("checksum_ok", .bool(raw.checksumOK)))
        rec.append(("frame", .object([("type", .int(Int(raw.type))), ("n", .int(Int(raw.count))), ("addr", .int(Int(raw.address)))])))
        if raw.checksumOK, raw.type == rs.replyType {
            rec.append(("registers", .object(regs.map { ($0.name, $0.value.jsonValue) })))
        }
        if red.bytes != raw.bytes { rec.append(("redacted", .bool(true))) }
        log.write("rx", rec)

        let now = Date()
        let isReply = raw.checksumOK && raw.type == rs.replyType && raw.payload.count == Int(raw.count)
        if isReply {
            let clock = ContinuousClock.now
            timedOut.removeAll { $0.until < clock }
            if let i = timedOut.firstIndex(where: { $0.address == Int(raw.address) && $0.count == Int(raw.count) }) {
                // Late reply to a read that already timed out: never hand it to the next request.
                timedOut.remove(at: i)
                log.write("late_reply", [("addr", .int(Int(raw.address))), ("n", .int(Int(raw.count)))])
                broadcast(.frame(IncomingFrame(characteristic: char, frame: red, identity: definition.identify(red, outgoing: false),
                                               registers: regs, receivedAt: now)))
                return
            }
        }
        if let p = pending, isReply, Int(raw.address) == p.address, Int(raw.count) == p.count {
            pending = nil
            let lat = ContinuousClock.now - p.started
            latency.record(lat)
            p.continuation.resume(returning: RegisterRead(address: p.address, count: Int(raw.count), bytes: red.payload,
                                                          registers: regs, latency: lat, receivedAt: now))
        }
        broadcast(.frame(IncomingFrame(characteristic: char, frame: red, identity: definition.identify(red, outgoing: false),
                                       registers: regs, receivedAt: now)))
    }

    // MARK: Lock

    private func acquire() async {
        if !busy {
            busy = true
            return
        }
        await withCheckedContinuation { waiters.append($0) }
    }

    private func release() {
        if waiters.isEmpty { busy = false } else { waiters.removeFirst().resume() }
    }

    // MARK: Reads

    /// Reads `count` bytes from `address` with the documented read frame.
    public func read(address: Int, count: Int, timeout: Duration? = nil) async throws -> RegisterRead {
        await acquire()
        defer { release() }
        return try await performRead(address: address, count: count, timeout: timeout)
    }

    /// Runs a documented query command (e.g. `read_status`).
    public func query(_ name: String) async throws -> RegisterRead {
        guard let c = definition.command(named: name) else { throw FiidoError.unknownCommand(name) }
        do {
            try policy.checkCommand(c, allowRestricted: false)
        } catch {
            refused(name, error)
            throw error
        }
        guard c.isQuery, let f = c.frame, let a = f.address, let n = f.count else { throw FiidoError.notAWrite(name) }
        // Clamped to 50 ms ... 30 s; the loader already refuses non-finite or negative values.
        let t = c.timeout.flatMap { Int(exactly: ($0 * 1000).rounded()) }.map { Duration.milliseconds(min(30_000, max(50, $0))) }
        return try await read(address: Int(a), count: Int(n), timeout: t)
    }

    private func performRead(address: Int, count: Int, timeout: Duration?) async throws -> RegisterRead {
        try policy.checkRead(address: address, count: count)
        guard isConnected, let ch = channel, let w = ch.write else { throw FiidoError.notConnected }
        let frame = definition.framing.readRequest(address: UInt8(address), count: UInt8(count))
        let id = nextID
        nextID += 1
        let limit = timeout ?? readTimeout
        return try await withCheckedThrowingContinuation { (c: CheckedContinuation<RegisterRead, Error>) in
            pending = Pending(id: id, address: address, count: count, started: .now, continuation: c)
            Task {
                do {
                    try await self.writeFrame(frame, channel: ch, writeChar: w, reason: "regread \(Hex.address(address))+\(count)")
                } catch {
                    self.fail(id, error)
                }
            }
            Task {
                try? await Task.sleep(for: limit)
                self.expire(id)
            }
        }
    }

    private func fail(_ id: Int, _ error: Error) {
        guard let p = pending, p.id == id else { return }
        pending = nil
        p.continuation.resume(throwing: error)
    }

    private func expire(_ id: Int) {
        guard let p = pending, p.id == id else { return }
        pending = nil
        latency.recordTimeout()
        timedOut.append((p.address, p.count, ContinuousClock.now + lateReplyWindow))
        log.write("timeout", [("addr", .int(p.address)), ("n", .int(p.count))])
        p.continuation.resume(throwing: FiidoError.timeout(address: p.address))
    }

    /// The only path to the radio for frames. Checks the policy every time.
    private func writeFrame(_ frame: [UInt8], channel ch: Channel, writeChar: String, reason: String) async throws {
        try policy.checkWrite(service: ch.service, characteristic: writeChar)
        log.write("tx", [("char", .string(writeChar)), ("hex", .string(Hex.string(frame))), ("reason", .string(reason))])
        try await transport.write(frame, characteristic: writeChar, service: ch.service, withResponse: ch.writeWithResponse)
    }

    // MARK: Sweep

    /// Reads `start...end` with the documented read frame in blocks of at most `max_read`.
    /// Blocks that get no reply are retried byte by byte, skipping sensitive addresses (a
    /// block that covers them is logged redacted, checksum masked). Logs a `register_dump`
    /// (sensitive addresses as null).
    public func sweep(from start: Int = 0x00, to end: Int = 0xFF, block: Int = 16,
                      progress: (@Sendable (Double) -> Void)? = nil) async throws -> SweepResult {
        let began = ContinuousClock.now, startedAt = Date()
        let size = max(1, min(block, definition.registerSpace.maxRead))
        let lo = max(0, start), hi = min(0xFF, end)
        var mem: [Int: UInt8?] = [:]
        var a = lo
        while a <= hi {
            try Task.checkCancellation()
            guard isConnected else { throw FiidoError.notConnected }
            let n = min(size, hi - a + 1)
            if let r = try? await read(address: a, count: n) {
                for i in 0 ..< n { mem[a + i] = i < r.bytes.count ? r.bytes[i] : nil }
            } else {
                // Byte by byte, never reading a sensitive address on its own.
                for i in 0 ..< n {
                    if definition.sensitiveAddresses.contains(a + i) {
                        mem[a + i] = .some(nil)
                        continue
                    }
                    let r = try? await read(address: a + i, count: 1)
                    mem[a + i] = r?.bytes.first
                }
            }
            a += n
            progress?(Double(a - lo) / Double(hi - lo + 1))
            try await Task.sleep(for: sweepDelay)
        }
        for s in definition.sensitiveAddresses where mem[s] != nil { mem[s] = .some(nil) }
        let pairs = mem.keys.sorted().map { k -> (String, JSONValue) in
            (String(format: "0x%02x", k), mem[k]!.map { .int(Int($0)) } ?? .null)
        }
        log.write("register_dump", [("memory", .object(pairs))])

        var decoded: [DecodedRegister] = []
        let sens = definition.sensitiveAddresses
        for r in definition.registers where r.address >= lo && r.address + r.size - 1 <= hi {
            // Sensitive bytes were never kept; a placeholder lets decodeRegister mask them.
            let bytes = (r.address ..< r.address + r.size).compactMap { a -> UInt8? in sens.contains(a) ? 0 : mem[a] ?? nil }
            guard r.isSensitive || bytes.count == r.size, let d = definition.decodeRegister(r, bytes: bytes) else { continue }
            decoded.append(d)
        }
        let undocumented = mem.keys.sorted().filter { mem[$0]! != nil && definition.register(covering: $0) == nil }
        return SweepResult(memory: mem, registers: decoded, undocumented: undocumented, startedAt: startedAt,
                           duration: ContinuousClock.now - began)
    }

    // MARK: GATT explorer

    /// Every service and characteristic, with values for readable, non-closed characteristics.
    /// Nothing is written and nothing new is subscribed.
    public func exploreGATT() async -> [GATTService] {
        var out = services
        let framed = Set(definition.allChannels.flatMap { [$0.notify, $0.write].compactMap { $0 } })
        for si in out.indices {
            for ci in out[si].characteristics.indices {
                let c = out[si].characteristics[ci]
                guard c.properties.contains(.read), !c.isClosed, !policy.isClosed(service: c.service, characteristic: c.uuid) else { continue }
                do {
                    var v = try await transport.read(characteristic: c.uuid, service: c.service)
                    if framed.contains(c.uuid) {
                        // A framed (fd channel) value can hold a register reply: redact it like rx.
                        // Anything that is not exactly one frame is shown and logged by size only.
                        guard let f = try? definition.framing.decode(v), f.bytes.count == v.count else {
                            out[si].characteristics[ci].readError = "framed value hidden (\(v.count) bytes)"
                            log.write("read", [("char", .string(c.uuid)), ("size", .int(v.count))])
                            continue
                        }
                        v = definition.redact(f).bytes
                    }
                    out[si].characteristics[ci].value = v
                    log.write("read", [("char", .string(c.uuid)), ("hex", .string(Hex.string(v)))])
                } catch {
                    out[si].characteristics[ci].readError = "\(error)"
                }
            }
        }
        return out
    }

    // MARK: Commands

    private func refused(_ what: String, _ error: Error) {
        log.write("refused", [("what", .string(what)), ("reason", .string((error as? LocalizedError)?.errorDescription ?? "\(error)"))])
    }

    /// Sends a documented write command with confirmation and read-back:
    ///
    /// 1. policy check (closed → refused; restricted, by flag or by what the command can write
    ///    (``SafetyFloors``) → refused unless the switch is on),
    /// 2. before-read of the target register (refused if it fails),
    /// 3. build the frame, decode it and check it against the command's template; check what it
    ///    changes against the before value (closed bits, restricted bits),
    /// 4. `confirm(plan)` (return false to cancel),
    /// 5. under the lock: policy re-check, fresh read that must equal the confirmed before value,
    ///    rebuild (must equal the confirmed frame), effect re-check, write,
    /// 6. wait ``settleTime``, read back, compare.
    public func send(_ name: String, arguments: [String: CommandArgument] = [:], confirm: ConfirmHandler) async throws -> CommandReport {
        guard let c = definition.command(named: name) else { throw FiidoError.unknownCommand(name) }
        do {
            try policy.checkCommand(c, allowRestricted: restricted.isOn)
        } catch {
            refused(name, error)
            throw error
        }
        guard !c.isQuery else { throw FiidoError.notAWrite(name) }
        guard let f = c.frame, let addr8 = f.address else { throw FiidoError.frame(.noFrame(name)) }
        let addr = Int(addr8)
        let len = c.rmw != nil ? 1 : max(1, (c.payload?.count ?? 0) + c.params.reduce(0) { $0 + ($1.type.fixedSize ?? 1) })
        let reg = definition.register(at: addr)

        do {
            // 1. Before-read.
            guard let before = try? await read(address: addr, count: len).bytes, before.count == len else {
                throw SafetyError.readBeforeWriteFailed(addr)
            }

            // 2. Plan.
            let frame: [UInt8]
            do {
                frame = try definition.build(c, arguments: arguments, current: before.first)
            } catch {
                throw FiidoError.frame(error)
            }
            let payload = try checkBuilt(frame, type: f.type, address: addr, length: len, template: f.count)
            let effect = try policy.checkWriteEffect(address: addr, before: before, payload: payload,
                                                     allowRestricted: restricted.isOn, what: name)
            let reason = policy.restrictionReason(of: c) ?? effect
            var notes: [String] = []
            if let s = c.status, s != "verified-t2" { notes.append("Status: \(s). Not verified on a T2.") }
            if let reason { notes.append("Restricted (\(reason)): may take the bike outside EU pedelec rules (25 km/h, no throttle).") }
            if c.rmw != nil { notes.append("Read-modify-write: only the bits this command owns change; the byte is re-read just before writing.") }
            if let n = c.note { notes.append(n) }
            let plan = WritePlan(command: name, summary: c.summary ?? name, address: addr, register: reg?.name, frameType: f.type,
                                 before: before, payload: payload, frame: frame, isRestricted: reason != nil,
                                 restrictedReason: reason, isReadModifyWrite: c.rmw != nil, status: c.status, notes: notes)

            // 3. Confirm.
            guard await confirm(plan) else {
                log.write("refused", [("what", .string(name)), ("reason", .string("not confirmed"))])
                throw FiidoError.cancelled
            }

            // 4 + 5. Exclusive: fresh read, write, read back.
            await acquire()
            defer { release() }
            try policy.checkCommand(c, allowRestricted: restricted.isOn)
            guard isConnected, let ch = channel, let w = ch.write else { throw FiidoError.notConnected }
            let now = try await freshBefore(address: addr, count: len, confirmed: before)
            let again: [UInt8]
            do {
                again = try definition.build(c, arguments: arguments, current: now.first)
            } catch {
                throw FiidoError.frame(error)
            }
            guard again == plan.frame else { throw SafetyError.frameChangedAfterConfirmation }
            let sent = try checkBuilt(again, type: f.type, address: addr, length: len, template: f.count)
            try policy.checkWriteEffect(address: addr, before: now, payload: sent, allowRestricted: restricted.isOn, what: name)
            let sentAt = Date()
            try await writeFrame(again, channel: ch, writeChar: w, reason: "cmd:\(name)")
            return await finish(plan: plan, name: name, addr: addr, len: len, before: now, payload: sent, frame: again,
                                sentAt: sentAt, args: arguments)
        } catch FiidoError.cancelled {
            throw FiidoError.cancelled
        } catch {
            refused(name, error)
            throw error
        }
    }

    /// Power-user raw register write. Only to documented, non-closed, non-sensitive registers with
    /// a documented write command (see ``SafetyPolicy/checkRawWrite(address:bytes:type:allowRestricted:)``),
    /// always with a fresh read that must match the confirmed value, and with read-back.
    public func writeRegister(address: Int, bytes: [UInt8], frameType: UInt8? = nil, confirm: ConfirmHandler) async throws -> CommandReport {
        let what = "raw write \(Hex.address(address))"
        let type = frameType ?? policy.writableAddresses[address]?.sorted().first ?? definition.registerSpace.replyType
        do {
            try policy.checkRawWrite(address: address, bytes: bytes, type: type, allowRestricted: restricted.isOn)
            let reg = definition.register(at: address)
            guard let before = try? await read(address: address, count: bytes.count).bytes, before.count == bytes.count else {
                throw SafetyError.readBeforeWriteFailed(address)
            }
            let frame = definition.framing.encode(type: type, address: UInt8(address), payload: bytes)
            let payload = try checkBuilt(frame, type: type, address: address, length: bytes.count, template: nil)
            guard payload == bytes else { throw SafetyError.frameChangedAfterConfirmation }
            let effect = try policy.checkWriteEffect(address: address, before: before, payload: bytes,
                                                     allowRestricted: restricted.isOn, what: what)
            let floorRestricted = policy.restrictedAddresses.contains(address)
            let reason = effect ?? (floorRestricted ? "legal" : nil)
            let plan = WritePlan(command: nil, summary: "Write \(Hex.string(bytes)) to \(reg?.name ?? Hex.address(address))", address: address,
                                 register: reg?.name, frameType: type, before: before, payload: bytes, frame: frame,
                                 isRestricted: reason != nil, restrictedReason: reason, isReadModifyWrite: false,
                                 status: reg?.status.rawValue, notes: ["Raw register write. Every byte is replaced."])
            guard await confirm(plan) else {
                log.write("refused", [("what", .string(what)), ("reason", .string("not confirmed"))])
                throw FiidoError.cancelled
            }
            await acquire()
            defer { release() }
            try policy.checkRawWrite(address: address, bytes: bytes, type: type, allowRestricted: restricted.isOn)
            guard isConnected, let ch = channel, let w = ch.write else { throw FiidoError.notConnected }
            let now = try await freshBefore(address: address, count: bytes.count, confirmed: before)
            _ = try checkBuilt(frame, type: type, address: address, length: bytes.count, template: nil)
            try policy.checkWriteEffect(address: address, before: now, payload: bytes, allowRestricted: restricted.isOn, what: what)
            let sentAt = Date()
            try await writeFrame(frame, channel: ch, writeChar: w, reason: "rawwrite \(Hex.address(address))")
            return await finish(plan: plan, name: what, addr: address, len: bytes.count, before: now, payload: bytes, frame: frame,
                                sentAt: sentAt, args: [:])
        } catch FiidoError.cancelled {
            throw FiidoError.cancelled
        } catch {
            refused(what, error)
            throw error
        }
    }

    /// The before value, read again under the lock after confirmation. It must equal what the
    /// confirm sheet showed; a failed read or any difference refuses the write.
    private func freshBefore(address: Int, count: Int, confirmed: [UInt8]) async throws -> [UInt8] {
        guard let now = try? await performRead(address: address, count: count, timeout: nil).bytes, now.count == count else {
            throw SafetyError.readBeforeWriteFailed(address)
        }
        guard now == confirmed else { throw SafetyError.registerChangedDuringConfirmation(address, before: confirmed, now: now) }
        return now
    }

    /// Decodes a frame about to be written and checks it against the command template: header,
    /// a documented write type, the target address, `n` equal to the payload length (and to the
    /// template's `n` when it has one), a good checksum and no trailing bytes. Returns the payload.
    private func checkBuilt(_ frame: [UInt8], type: UInt8, address: Int, length: Int, template: UInt8?) throws -> [UInt8] {
        let d: FiidoFrame
        do {
            d = try definition.framing.decode(frame)
        } catch {
            throw SafetyError.builtFrameMismatch("does not decode: \(error)")
        }
        guard d.checksumOK else { throw SafetyError.builtFrameMismatch("bad checksum") }
        guard d.type == type, SafetyFloors.writeTypes.contains(d.type), d.type != definition.registerSpace.readType else {
            throw SafetyError.builtFrameMismatch("type \(Hex.string([d.type])), expected \(Hex.string([type]))")
        }
        guard Int(d.address) == address else { throw SafetyError.builtFrameMismatch("address \(Hex.address(Int(d.address)))") }
        guard !d.payload.isEmpty, d.payload.count == length, Int(d.count) == length, template.map({ $0 == d.count }) ?? true else {
            throw SafetyError.builtFrameMismatch("length \(d.payload.count), expected \(length)")
        }
        return d.payload
    }

    /// Settle, read back (lock held by the caller), judge and log.
    private func finish(plan: WritePlan, name: String, addr: Int, len: Int, before: [UInt8]?, payload: [UInt8], frame: [UInt8],
                        sentAt: Date, args: [String: CommandArgument]) async -> CommandReport {
        try? await Task.sleep(for: settleTime)
        var after: [UInt8]?
        let outcome: CommandOutcome
        do {
            let r = try await performRead(address: addr, count: len, timeout: nil)
            after = r.bytes
            // Same order as the scanner: "took effect" first.
            if r.bytes == payload {
                outcome = .tookEffect
            } else if let before, r.bytes == before {
                outcome = .unchanged
            } else {
                outcome = .differs(expected: payload, actual: r.bytes)
            }
        } catch {
            outcome = .noReadback("\(error)")
        }
        let argsJSON = JSONValue.object(args.sorted { $0.key < $1.key }.map { k, v in
            switch v {
            case let .value(i): return (k, .int(i))
            case let .label(s): return (k, .string(s))
            }
        })
        log.write("command", [
            ("name", .string(name)), ("addr", .string(Hex.address(addr))), ("args", argsJSON),
            ("before", before.map { .string(Hex.string($0)) } ?? .null), ("sent", .string(Hex.string(frame))),
            ("after", after.map { .string(Hex.string($0)) } ?? .null), ("result", .string(outcome.description)),
        ])
        return CommandReport(id: UUID(), plan: plan, before: before, after: after, outcome: outcome, sentAt: sentAt)
    }

    /// Subscribes to one more characteristic (GATT explorer). Only documented notify
    /// characteristics pass the policy, so in practice this only re-subscribes those.
    public func subscribe(characteristic: String, service: String) async throws {
        do {
            try policy.checkSubscribe(service: service, characteristic: characteristic)
        } catch {
            refused("subscribe \(BLEUUID.normalize(characteristic))", error)
            log.write("subscribe_skipped", [("char", .string(BLEUUID.normalize(characteristic))), ("reason", .string("\(error)"))])
            throw error
        }
        try await transport.setNotify(true, characteristic: characteristic, service: service)
        log.write("subscribe", [("char", .string(BLEUUID.normalize(characteristic)))])
    }
}
