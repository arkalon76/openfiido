import Foundation

/// Why FiidoKit refused to do something. Every refusal is a `SafetyError`; nothing
/// is sent to the bike when one is thrown.
public enum SafetyError: Error, Equatable, Sendable, LocalizedError {
    case closedService(String)
    case closedCharacteristic(String)
    case readOnlyService(String)
    case undocumentedCharacteristic(String)
    case notSubscribable(String)
    case closedCommand(String, reason: String)
    case restricted(String, reason: String)
    case unknownRegister(Int)
    case closedRegister(Int, String)
    case sensitiveRegister(Int, String)
    case unknownStatusRegister(Int, String)
    case opaqueRegister(Int, String)
    case notAtRegisterStart(Int)
    case exceedsRegisterSize(Int, size: Int, length: Int)
    case undocumentedFrameType(UInt8)
    case undocumentedFrame(String)
    case closedBitsWouldChange(Int, mask: UInt8)
    case readBeforeWriteFailed(Int)
    case registerChangedDuringConfirmation(Int, before: [UInt8], now: [UInt8])
    case readOutsideRegisterSpace(Int, Int)
    case notDocumentedWritable(Int, String)
    case writeTypeNotDocumented(Int, UInt8)
    case builtFrameMismatch(String)
    case frameChangedAfterConfirmation

    public var errorDescription: String? {
        switch self {
        case let .closedService(s): return "Service \(s) is a firmware-update/closed service. FiidoKit never writes to it or subscribes to it."
        case let .closedCharacteristic(c): return "Characteristic \(c) is closed. FiidoKit never writes to it or subscribes to it."
        case let .readOnlyService(s): return "Service \(s) is a standard read-only service."
        case let .undocumentedCharacteristic(c): return "Characteristic \(c) is not the documented write characteristic; writes go only there."
        case let .notSubscribable(c): return "Characteristic \(c) is not a documented notify characteristic; FiidoKit does not subscribe to it."
        case let .closedCommand(n, r): return "'\(n)' is part of a closed area of the protocol (\(r)). It is never sent."
        case let .restricted(n, r): return "'\(n)' is restricted (\(r)): it can take the bike outside EU pedelec rules. Turn on \"allow restricted\" first."
        case let .unknownRegister(a): return "Register \(Hex.address(a)) is not documented. Writes to unknown addresses are refused."
        case let .closedRegister(a, n): return "Register \(Hex.address(a)) (\(n)) is closed."
        case let .sensitiveRegister(a, n): return "Register \(Hex.address(a)) (\(n)) is sensitive. It is never written or shown."
        case let .unknownStatusRegister(a, n): return "Register \(Hex.address(a)) (\(n)) has status 'unknown'; its meaning is not documented, so raw writes are refused."
        case let .opaqueRegister(a, n): return "Register \(Hex.address(a)) (\(n)) is an undecoded hex block; raw writes are refused."
        case let .notAtRegisterStart(a): return "Address \(Hex.address(a)) is inside a register, not at its start."
        case let .exceedsRegisterSize(a, size, len): return "\(len) bytes do not fit register \(Hex.address(a)) (\(size) bytes)."
        case let .undocumentedFrameType(t): return "Frame type \(Hex.address(Int(t))) is not a documented write type."
        case let .undocumentedFrame(s): return "Frame is not a documented frame: \(s)."
        case let .closedBitsWouldChange(a, m): return "The write would change closed bits 0x\(Hex.byte(m)) of register \(Hex.address(a)) (e.g. Bike Guard). Refused."
        case let .readBeforeWriteFailed(a): return "Could not read register \(Hex.address(a)) just before the write; not writing."
        case let .registerChangedDuringConfirmation(a, b, n): return "Register \(Hex.address(a)) changed from \(Hex.string(b)) to \(Hex.string(n)) while waiting for confirmation; nothing written. Try again."
        case let .readOutsideRegisterSpace(a, n): return "Read \(Hex.address(a))+\(n) is outside 0x00-0xFF or larger than max_read."
        case let .notDocumentedWritable(a, n): return "Register \(Hex.address(a)) (\(n)) has no documented write command, so raw writes to it are refused."
        case let .writeTypeNotDocumented(a, t): return "No documented command writes register \(Hex.address(a)) with frame type \(Hex.address(Int(t)))."
        case let .builtFrameMismatch(s): return "The frame built for this write does not match its documented template (\(s)); not writing."
        case .frameChangedAfterConfirmation: return "The frame to send differs from the one that was confirmed; not writing."
        }
    }
}

/// Errors that are not safety refusals.
public enum FiidoError: Error, Equatable, Sendable, LocalizedError {
    case notConnected
    case alreadyConnected
    case bluetoothUnavailable(String)
    /// The adapter is in a known non-ready state (off, not allowed, unsupported).
    case bluetoothNotReady(BluetoothState)
    case deviceNotFound
    case connectFailed(String)
    case disconnected
    case timeout(address: Int)
    case characteristicNotFound(String)
    case channelMissing
    case unknownCommand(String)
    case notAWrite(String)
    case frame(FrameError)
    case cancelled
    case transport(String)

    public var errorDescription: String? {
        switch self {
        case .notConnected: return "Not connected."
        case .alreadyConnected: return "Already connected. The bike accepts one connection at a time."
        case let .bluetoothUnavailable(s): return "Bluetooth is unavailable: \(s)."
        case let .bluetoothNotReady(st):
            switch st {
            case .poweredOff: return "Bluetooth is off."
            case .unauthorized: return "OpenFiido is not allowed to use Bluetooth (System Settings → Privacy & Security → Bluetooth)."
            case .unsupported: return "This Mac does not support Bluetooth LE."
            default: return "Bluetooth is not ready (\(st.rawValue))."
            }
        case .deviceNotFound: return "Device not found."
        case let .connectFailed(s): return "Connect failed: \(s)."
        case .disconnected: return "The bike disconnected."
        case let .timeout(a): return "No reply for register \(Hex.address(a))."
        case let .characteristicNotFound(c): return "Characteristic \(c) not found on this device."
        case .channelMissing: return "The documented Fd channel (ffe0/ffe1/ffe2) is not on this device."
        case let .unknownCommand(c): return "Unknown command '\(c)'."
        case let .notAWrite(c): return "'\(c)' is a query; use query()."
        case let .frame(e): return e.description
        case .cancelled: return "Cancelled; nothing was written."
        case let .transport(s): return s
        }
    }
}

/// The write-safety policy. Mirrors `scanner/src/fiidoscan/safety.py` and adds the
/// app's stricter rules (documented write characteristic only, raw-write limits,
/// closed bits).
///
/// The built-in deny lists cannot be removed by editing the YAML; the YAML's
/// `safety:` lists only add to them.
public struct SafetyPolicy: Sendable {
    /// Firmware-update / bootloader / vendor OTA services (from safety.py `DENY_SERVICES`).
    public static let builtInDenyServices: Set<String> = [
        BLEUUID.normalize("fe59"),                // Nordic Secure DFU
        "00001530-1212-efde-1523-785feabcd123",   // Nordic legacy DFU
        "00010203-0405-0607-0809-0a0b0c0d1912",   // Telink OTA
        BLEUUID.normalize("fef5"),                // Dialog SUOTA
        "f000ffc0-0451-4000-b000-000000000000",   // TI OAD
        "0000ae00-0000-1000-8000-00805f9b34fb",   // common Chinese module OTA (JieLi/Bluetrum)
    ]

    /// From safety.py `DENY_CHARACTERISTICS`.
    public static let builtInDenyCharacteristics: Set<String> = [
        "8ec90001-f315-4f60-9fb8-838830daea50",   // Nordic DFU control point
        "8ec90002-f315-4f60-9fb8-838830daea50",   // Nordic DFU packet
        "8ec90003-f315-4f60-9fb8-838830daea50",   // Buttonless DFU
        "8ec90004-f315-4f60-9fb8-838830daea50",
        "00001531-1212-efde-1523-785feabcd123",   // Nordic legacy DFU control point (app addition)
        "00001532-1212-efde-1523-785feabcd123",   // Nordic legacy DFU packet (app addition)
    ]

    /// Standard services we never write (safety.py `READ_ONLY_SERVICES`).
    public static let readOnlyServices: Set<String> = [
        BLEUUID.normalize("1800"), BLEUUID.normalize("1801"), BLEUUID.normalize("180a"), BLEUUID.normalize("180f"),
    ]

    public let denyServices: Set<String>
    public let denyCharacteristics: Set<String>
    /// Documented write characteristics (channels and alt_channels).
    public let writeCharacteristics: Set<String>
    /// Documented notify characteristics (channels and alt_channels).
    public let notifyCharacteristics: Set<String>
    public let definition: ProtocolDefinition?

    public init(_ definition: ProtocolDefinition?) {
        self.definition = definition
        denyServices = Self.builtInDenyServices.union(definition?.forbiddenServices ?? [])
        denyCharacteristics = Self.builtInDenyCharacteristics.union(definition?.forbiddenCharacteristics ?? [])
        let chans = definition?.allChannels ?? []
        writeCharacteristics = Set(chans.compactMap(\.write))
        notifyCharacteristics = Set(chans.compactMap(\.notify))
    }

    /// Built-in lists only; used by transports as a second line of defence.
    public static let builtIn = SafetyPolicy(nil)

    // MARK: GATT

    public func isClosed(service: String, characteristic: String) -> Bool {
        denyServices.contains(BLEUUID.normalize(service)) || denyCharacteristics.contains(BLEUUID.normalize(characteristic))
    }

    /// Deny lists and read-only services (the scanner's `check_write`).
    public func checkNotDenied(service: String, characteristic: String) throws(SafetyError) {
        let s = BLEUUID.normalize(service), c = BLEUUID.normalize(characteristic)
        if denyServices.contains(s) { throw .closedService(s) }
        if denyCharacteristics.contains(c) { throw .closedCharacteristic(c) }
        if Self.readOnlyServices.contains(s) { throw .readOnlyService(s) }
    }

    /// Full write check: deny lists, then "writes only go to a documented write characteristic".
    public func checkWrite(service: String, characteristic: String) throws(SafetyError) {
        try checkNotDenied(service: service, characteristic: characteristic)
        if definition != nil, !writeCharacteristics.contains(BLEUUID.normalize(characteristic)) {
            throw .undocumentedCharacteristic(BLEUUID.normalize(characteristic))
        }
    }

    /// Subscribing writes the CCCD: refused on closed services, and only documented
    /// notify characteristics are subscribed.
    public func checkSubscribe(service: String, characteristic: String) throws(SafetyError) {
        let s = BLEUUID.normalize(service), c = BLEUUID.normalize(characteristic)
        if denyServices.contains(s) { throw .closedService(s) }
        if denyCharacteristics.contains(c) { throw .closedCharacteristic(c) }
        if definition != nil, !notifyCharacteristics.contains(c) { throw .notSubscribable(c) }
    }

    // MARK: Commands

    /// The scanner's `check_command`, closed first. `allowRestricted` is the app switch.
    public func checkCommand(_ c: CommandDefinition, allowRestricted: Bool) throws(SafetyError) {
        if c.closedFlag { throw .closedCommand(c.name, reason: "closed: true") }
        if c.status == "closed" { throw .closedCommand(c.name, reason: "status: closed") }
        if c.kind.isForbidden { throw .closedCommand(c.name, reason: "kind \(c.kind.name)") }
        if c.hasRawFrame { throw .closedCommand(c.name, reason: "raw frames are never sent") }
        guard let def = definition else { return }
        guard let f = c.frame else { throw .closedCommand(c.name, reason: "no frame") }
        if f.type == def.registerSpace.readType {
            if let a = f.address, let n = f.count { try checkRead(address: Int(a), count: Int(n)) }
        } else {
            guard def.registerSpace.writeTypes.contains(f.type), SafetyFloors.writeTypes.contains(f.type) else { throw .undocumentedFrameType(f.type) }
            guard let a = f.address else { throw .undocumentedFrame("write without address") }
            // The target range must not touch a closed or sensitive register.
            let len = max(1, (c.payload?.count ?? 0) + (c.rmw != nil ? 1 : 0) + c.params.reduce(0) { $0 + ($1.type.fixedSize ?? 1) })
            try checkNotClosedOrSensitive(address: Int(a), length: len)
            if let rmw = c.rmw, (rmw.set | rmw.clear) & closedMask(Int(a)) != 0 {
                throw .closedBitsWouldChange(Int(a), mask: (rmw.set | rmw.clear) & closedMask(Int(a)))
            }
        }
        if let why = restrictionReason(of: c), !allowRestricted { throw .restricted(c.name, reason: why) }
    }

    /// Why a command is restricted: its `restricted:` flag, or what it writes
    /// (``SafetyFloors/restriction(of:)``). nil = not restricted.
    public func restrictionReason(of c: CommandDefinition) -> String? {
        c.restricted ?? SafetyFloors.restriction(of: c)
    }

    /// Bits at `address` that writes must leave unchanged (file `closed_bits` plus the floor).
    public func closedMask(_ address: Int) -> UInt8 {
        (definition?.register(at: address)?.closedBitMask ?? 0) | (SafetyFloors.closedBits[address] ?? 0)
    }

    /// Checks what a write actually does, given the value read just before it: closed bits must
    /// not change, and writes that cross a legal limit (``SafetyFloors/restriction(address:before:payload:)``)
    /// need the switch. Returns the restriction reason (nil = none).
    @discardableResult
    public func checkWriteEffect(address: Int, before: [UInt8], payload: [UInt8], allowRestricted: Bool, what: String) throws(SafetyError) -> String? {
        try checkNotClosedOrSensitive(address: address, length: payload.count)
        for (i, b) in payload.enumerated() {
            let m = closedMask(address + i)
            let prev: UInt8? = i < before.count ? before[i] : nil
            if m != 0, prev.map({ ($0 ^ b) & m != 0 }) ?? true { throw .closedBitsWouldChange(address + i, mask: m) }
        }
        let why = SafetyFloors.restriction(address: address, before: before, payload: payload)
        if let why, !allowRestricted { throw .restricted(what, reason: why) }
        return why
    }

    /// Reads use the documented read frame only, within 0x00-0xFF and `max_read`.
    public func checkRead(address: Int, count: Int) throws(SafetyError) {
        let maxRead = definition?.registerSpace.maxRead ?? 0x35
        guard (0 ... 0xFF).contains(address), count >= 1, count <= maxRead, address + count <= 0x100 else {
            throw .readOutsideRegisterSpace(address, count)
        }
    }

    func checkNotClosedOrSensitive(address: Int, length: Int) throws(SafetyError) {
        let range = address ..< address + length
        if let a = range.first(where: { SafetyFloors.closedAddresses.contains($0) || SafetyFloors.sensitiveAddresses.contains($0) }) {
            throw .closedRegister(a, definition?.register(covering: a)?.name ?? "closed area")
        }
        guard let def = definition else { return }
        if let a = range.first(where: { def.sensitiveAddresses.contains($0) }) {
            throw .sensitiveRegister(a, def.register(covering: a)?.name ?? "sensitive")
        }
        for r in def.registers where r.byteRange.overlaps(range) {
            if r.isSensitive { throw .sensitiveRegister(r.address, r.name) }
            if r.isClosed { throw .closedRegister(r.address, r.name) }
        }
    }

    /// Registers that restricted commands write (0x27, 0x2B, 0x3C, …). Raw writes to them
    /// count as restricted too.
    public var restrictedAddresses: Set<Int> {
        Set((definition?.commands ?? []).filter { $0.isRestricted && !$0.isQuery }.compactMap(\.targetAddress))
            .union(SafetyFloors.restrictedAddresses)
    }

    /// Registers that a documented, non-closed write command targets, with the frame types used.
    public var writableAddresses: [Int: Set<UInt8>] {
        var out: [Int: Set<UInt8>] = [:]
        for c in definition?.commands ?? [] where !c.isQuery && !c.isClosed {
            if let f = c.frame, let a = f.address { out[Int(a), default: []].insert(f.type) }
        }
        return out
    }

    /// Power-user raw register write (rule 7): only to the start of a documented, non-closed,
    /// non-sensitive register with a known meaning, within its size.
    ///
    /// Stricter than rule 7 (conservative): the register must also be the target of a documented,
    /// non-closed write command, and the frame type must be one such a command uses. So
    /// registers with no documented write (odometer, 0x58 guard time, version bytes …) are never
    /// raw-written.
    public func checkRawWrite(address: Int, bytes: [UInt8], type: UInt8, allowRestricted: Bool) throws(SafetyError) {
        guard let def = definition else { throw .unknownRegister(address) }
        guard def.registerSpace.writeTypes.contains(type), SafetyFloors.writeTypes.contains(type) else { throw .undocumentedFrameType(type) }
        guard let r = def.register(at: address) else {
            if def.register(covering: address) != nil { throw .notAtRegisterStart(address) }
            throw .unknownRegister(address)
        }
        if r.isSensitive { throw .sensitiveRegister(address, r.name) }
        if r.isClosed { throw .closedRegister(address, r.name) }
        if r.status == .unknown { throw .unknownStatusRegister(address, r.name) }
        if r.type == .hex { throw .opaqueRegister(address, r.name) }
        guard let types = writableAddresses[address] else { throw .notDocumentedWritable(address, r.name) }
        guard types.contains(type) else { throw .writeTypeNotDocumented(address, type) }
        guard !bytes.isEmpty, bytes.count <= r.size else { throw .exceedsRegisterSize(address, size: r.size, length: bytes.count) }
        try checkNotClosedOrSensitive(address: address, length: bytes.count)
        if restrictedAddresses.contains(address), !allowRestricted {
            throw .restricted("raw write \(Hex.address(address))", reason: "legal")
        }
    }
}
