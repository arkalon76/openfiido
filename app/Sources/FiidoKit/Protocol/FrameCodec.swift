import Foundation

/// One `46 64 <type> <n> <addr> <data…> <xor>` frame.
///
/// FiidoKit only hands out frames whose sensitive bytes are already redacted
/// (see ``ProtocolDefinition/redact(_:)``); raw sensitive bytes only live inside
/// the reassembler long enough to check the checksum.
public struct FiidoFrame: Sendable, Equatable {
    public let type: UInt8
    /// `n`: payload length, or for a read request the number of bytes requested.
    public let count: UInt8
    public let address: UInt8
    public let payload: [UInt8]
    public let checksum: UInt8
    /// The whole frame as bytes.
    public let bytes: [UInt8]
    public let checksumOK: Bool

    public var hex: String { Hex.string(bytes) }
}

public enum FrameError: Error, Equatable, Sendable, CustomStringConvertible {
    case tooShort
    case badHeader
    case payloadLength
    case trailingBytes(Int)
    case missingParameter(String)
    case parameterOutOfRange(String, Int)
    case notAWriteCommand(String)
    case needsCurrentValue(String)
    case noFrame(String)

    public var description: String {
        switch self {
        case .tooShort: return "frame too short"
        case .badHeader: return "frame does not start with the protocol header"
        case .payloadLength: return "payload length out of range"
        case let .trailingBytes(n): return "\(n) trailing bytes"
        case let .missingParameter(p): return "missing parameter '\(p)'"
        case let .parameterOutOfRange(p, v): return "parameter '\(p)'=\(v) is out of range"
        case let .notAWriteCommand(c): return "'\(c)' is not a write"
        case let .needsCurrentValue(c): return "command '\(c)' is read-modify-write; read the register first"
        case let .noFrame(c): return "command '\(c)' has no frame"
        }
    }
}

/// Encoder/decoder for the Fd framing. XOR of every preceding byte, big-endian values.
public struct FrameCodec: Sendable {
    public let header: [UInt8]
    /// Frames of this type carry no payload: `n` is the number of bytes requested.
    public let readType: UInt8

    public init(header: [UInt8] = [0x46, 0x64], readType: UInt8 = 0x55) {
        self.header = header
        self.readType = readType
    }

    public static func xor(_ bytes: some Sequence<UInt8>) -> UInt8 {
        bytes.reduce(0, ^)
    }

    /// Header + type + n + addr.
    public var headerLength: Int { header.count + 3 }

    /// Builds a frame. `count` defaults to the payload length.
    public func encode(type: UInt8, count: UInt8? = nil, address: UInt8, payload: [UInt8] = []) -> [UInt8] {
        var out = header
        out.append(type)
        out.append(count ?? UInt8(truncatingIfNeeded: payload.count))
        out.append(address)
        out.append(contentsOf: payload)
        out.append(Self.xor(out))
        return out
    }

    /// The documented read request: `46 64 55 <n> <addr> <xor>`.
    public func readRequest(address: UInt8, count: UInt8) -> [UInt8] {
        encode(type: readType, count: count, address: address)
    }

    /// Total frame length once type and n are known.
    public func frameLength(type: UInt8, count: UInt8) -> Int {
        headerLength + (type == readType ? 0 : Int(count)) + 1
    }

    public func decode(_ bytes: [UInt8]) throws(FrameError) -> FiidoFrame {
        guard bytes.count >= headerLength + 1 else { throw .tooShort }
        guard Array(bytes.prefix(header.count)) == header else { throw .badHeader }
        let h = header.count
        let type = bytes[h], count = bytes[h + 1], addr = bytes[h + 2]
        let want = frameLength(type: type, count: count)
        if bytes.count < want { throw .payloadLength }
        if bytes.count > want { throw .trailingBytes(bytes.count - want) }
        let payload = Array(bytes[headerLength ..< want - 1])
        let sum = bytes[want - 1]
        return FiidoFrame(type: type, count: count, address: addr, payload: payload, checksum: sum, bytes: bytes,
                          checksumOK: Self.xor(bytes[0 ..< want - 1]) == sum)
    }
}

/// Reassembles notifications that arrive split across chunks (20 bytes at the default MTU).
///
/// Works byte by byte: find the header, read type and n, then wait for the rest.
/// Complete frames are returned raw (callers redact them with
/// ``ProtocolDefinition/redact(_:)`` before logging or passing them on). Chunks and bytes
/// that never formed a frame are only reported by size: they are never logged as hex,
/// because a chunk can carry part of a sensitive register (and the checksum that gives it back).
///
/// Differences from the scanner's `split_stream` (documented, intentional):
/// a complete frame with a bad checksum is returned with `checksumOK == false`
/// instead of stalling the buffer, and a partial frame older than `staleAfter`
/// is dropped when new data arrives.
public struct FrameReassembler: Sendable {
    public struct Output: Sendable {
        /// Size of the chunk (logged as `rx_chunk` `size`).
        public var chunkSize = 0
        /// Complete frames (raw, unredacted: redact before passing them on).
        public var frames: [FiidoFrame] = []
        /// Sizes of byte runs that never formed a frame (garbage, stale partial frames).
        public var dropped: [Int] = []
    }

    public let codec: FrameCodec
    public var staleAfter: TimeInterval = 2.0
    /// Reported as dropped once this much garbage piles up (like the scanner's 512-byte rule).
    public var maxGarbage = 512

    private var buf: [UInt8] = []
    private var garbage = 0
    private var lastByteAt: Date = .distantPast

    public init(codec: FrameCodec) {
        self.codec = codec
    }

    public var pendingByteCount: Int { buf.count }

    public mutating func reset() {
        buf.removeAll()
        garbage = 0
    }

    public mutating func ingest(_ chunk: [UInt8], at now: Date = Date()) -> Output {
        var out = Output()
        out.chunkSize = chunk.count
        if !buf.isEmpty, now.timeIntervalSince(lastByteAt) > staleAfter {
            out.dropped.append(buf.count)
            buf.removeAll()
        }
        lastByteAt = now
        let h = codec.header
        for b in chunk {
            if buf.count < h.count {
                if b == h[buf.count] {
                    buf.append(b)
                } else if b == h[0] {
                    garbage += buf.count
                    buf = [b]
                } else {
                    garbage += buf.count + 1
                    buf.removeAll()
                }
            } else {
                buf.append(b)
                if buf.count >= codec.headerLength {
                    let want = codec.frameLength(type: buf[h.count], count: buf[h.count + 1])
                    if buf.count == want {
                        if let f = try? codec.decode(buf) { out.frames.append(f) } else { out.dropped.append(buf.count) }
                        buf.removeAll()
                    }
                }
            }
            if garbage > maxGarbage {
                out.dropped.append(garbage)
                garbage = 0
            }
        }
        if garbage > 0, buf.isEmpty {
            out.dropped.append(garbage)
            garbage = 0
        }
        return out
    }
}

// MARK: - Building commands

/// A command argument: a number, or one of the parameter's enum labels.
public enum CommandArgument: Sendable, Hashable, ExpressibleByIntegerLiteral, ExpressibleByStringLiteral {
    case value(Int)
    case label(String)
    public init(integerLiteral value: Int) { self = .value(value) }
    public init(stringLiteral value: String) { self = .label(value) }
}

extension ProtocolDefinition {
    /// Encodes a documented command, like the scanner's `Protocol.build()`.
    ///
    /// - Parameter current: the register's current byte, required for `rmw:` commands.
    ///   Callers that talk to a bike should use ``BikeConnection/send(_:arguments:confirm:)``,
    ///   which takes that value from a fresh read.
    public func build(_ command: CommandDefinition, arguments: [String: CommandArgument] = [:], current: UInt8? = nil) throws(FrameError) -> [UInt8] {
        guard !command.hasRawFrame else { throw .noFrame(command.name) }
        guard let f = command.frame else { throw .noFrame(command.name) }
        var payload = command.payload ?? []
        if let rmw = command.rmw {
            guard let current else { throw .needsCurrentValue(command.name) }
            payload = [rmw.apply(to: current)]
        }
        for p in command.params {
            let arg = arguments[p.name] ?? p.defaultValue.map { .value($0) }
            guard let arg else { throw .missingParameter(p.name) }
            payload += try encode(arg, for: p)
        }
        return framing.encode(type: f.type, count: f.count, address: f.address ?? 0, payload: payload)
    }

    public func build(_ name: String, arguments: [String: CommandArgument] = [:], current: UInt8? = nil) throws -> [UInt8] {
        guard let c = command(named: name) else { throw FiidoError.unknownCommand(name) }
        return try build(c, arguments: arguments, current: current)
    }

    func encode(_ arg: CommandArgument, for p: CommandParameter) throws(FrameError) -> [UInt8] {
        var v: Int
        switch arg {
        case let .value(i):
            v = i
        case let .label(s):
            if let hit = p.enumLabels.first(where: { $0.value.lowercased() == s.lowercased() }) {
                v = hit.key
            } else if let i = JSONValue.parseInt(s) {
                v = i
            } else {
                throw .missingParameter(p.name)
            }
        }
        if let scale = p.scale, scale != 0 {
            let scaled = (Double(v) / scale).rounded()
            guard scale.isFinite, let i = Int(exactly: scaled) else { throw .parameterOutOfRange(p.name, v) }
            v = i
        }
        if let lo = p.min, v < lo { throw .parameterOutOfRange(p.name, v) }
        if let hi = p.max, v > hi { throw .parameterOutOfRange(p.name, v) }
        // Stricter than the scanner: an enum list is the list of allowed values.
        if !p.enumLabels.isEmpty, p.enumLabels[v] == nil { throw .parameterOutOfRange(p.name, v) }
        guard let size = p.type.fixedSize else { throw .parameterOutOfRange(p.name, v) }
        if p.type.isSigned {
            let lim = 1 << (size * 8 - 1)
            guard v >= -lim, v < lim else { throw .parameterOutOfRange(p.name, v) }
        } else {
            guard v >= 0, v < 1 << (size * 8) else { throw .parameterOutOfRange(p.name, v) }
        }
        let u = UInt64(bitPattern: Int64(v))
        let be = (0 ..< size).map { UInt8(truncatingIfNeeded: u >> (8 * UInt64(size - 1 - $0))) }
        return p.type.isLittleEndian ? be.reversed() : be
    }
}

// MARK: - Identifying frames

/// What a frame is, in protocol terms.
public enum FrameIdentity: Sendable, Equatable {
    /// A read request (`55`). `command` is the documented query with the same n and addr, if any.
    case readRequest(address: Int, count: Int, command: String?)
    /// A register reply from the bike (`AA`, received).
    case registerReply(address: Int, registers: [String])
    /// A write frame (`AA`/`FF` sent). `commands` lists the documented commands that would produce it.
    case write(type: UInt8, address: Int, commands: [String])
    /// Anything else.
    case unknown
}

extension ProtocolDefinition {
    /// Identify a frame. `outgoing` tells writes (phone → bike) from replies (bike → phone),
    /// since both use type `AA`.
    public func identify(_ f: FiidoFrame, outgoing: Bool) -> FrameIdentity {
        if f.type == registerSpace.readType {
            let cmd = commands.first { $0.isQuery && $0.frame?.type == f.type && $0.frame?.address == f.address && $0.frame?.count == f.count }
            return .readRequest(address: Int(f.address), count: Int(f.count), command: cmd?.name)
        }
        if !outgoing, f.type == registerSpace.replyType {
            let start = Int(f.address)
            let names = registers.filter { $0.address >= start && $0.address + $0.size <= start + f.payload.count }.map(\.name)
            return .registerReply(address: start, registers: names)
        }
        if outgoing, registerSpace.writeTypes.contains(f.type) {
            let hits = commands.filter { c in
                guard let t = c.frame, t.type == f.type, t.address == f.address, !c.isQuery else { return false }
                if let p = c.payload, c.params.isEmpty, c.rmw == nil { return p == f.payload }
                if let rmw = c.rmw, f.payload.count == 1 {
                    // Consistent with the rmw mask: set bits set, cleared bits clear.
                    return f.payload[0] & rmw.set == rmw.set && f.payload[0] & rmw.clear == 0
                }
                if !c.params.isEmpty { return (try? build(c, arguments: [c.params[0].name: .value(Int(f.payload.first ?? 0))])) == f.bytes }
                return false
            }.map(\.name)
            return .write(type: f.type, address: Int(f.address), commands: hits)
        }
        return .unknown
    }
}
