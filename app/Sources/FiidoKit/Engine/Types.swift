import Foundation
import Synchronization

/// The app-level "allow restricted commands" switch (safety rule 3).
///
/// Off by default, never persisted: every launch starts with it off. Turning it on does not
/// skip confirmation; each restricted send still goes through the confirm handler.
/// Thread-safe; ``BikeConnection`` reads it again right before every write.
///
/// Only a build compiled with `-DOPENFIIDO_RESTRICTED` (`OPENFIIDO_RESTRICTED=1 ./build.sh`) can
/// turn it on. In a normal build it stays off, so every restricted write is refused.
public final class RestrictedSwitch: Sendable {
    #if OPENFIIDO_RESTRICTED
    public static let isBuilt = true
    #else
    public static let isBuilt = false
    #endif

    private let value = Mutex(false)
    public init() {}
    public var isOn: Bool {
        get { Self.isBuilt && value.withLock { $0 } }
        set { value.withLock { $0 = Self.isBuilt && newValue } }
    }
}

/// What will be written, shown to the user before a write. The confirm handler gets this.
public struct WritePlan: Sendable, Equatable {
    /// Documented command name, or nil for a raw register write.
    public let command: String?
    public let summary: String
    public let address: Int
    public let register: String?
    public let frameType: UInt8
    /// Register bytes read just before (sensitive bytes never appear: such writes are refused).
    public let before: [UInt8]?
    /// Payload bytes that will be written.
    public let payload: [UInt8]
    /// The exact frame.
    public let frame: [UInt8]
    public let isRestricted: Bool
    /// `restricted:` reason from the YAML (e.g. "legal").
    public let restrictedReason: String?
    public let isReadModifyWrite: Bool
    public let status: String?
    /// Plain-language notes: experimental status, what changes, legal warnings.
    public let notes: [String]

    public var frameHex: String { Hex.string(frame) }
}

/// Result of a write, judged by reading the register back.
public enum CommandOutcome: Sendable, Equatable, CustomStringConvertible {
    /// The register now holds what was written.
    case tookEffect
    /// The register still holds the value it had before.
    case unchanged
    /// The register changed, but not to what was written.
    case differs(expected: [UInt8], actual: [UInt8])
    /// The read-back failed (timeout, disconnect).
    case noReadback(String)

    public var description: String {
        switch self {
        case .tookEffect: return "took effect"
        case .unchanged: return "unchanged"
        case let .differs(e, a): return "differs (expected \(Hex.string(e)), got \(Hex.string(a)))"
        case let .noReadback(r): return "no read-back (\(r))"
        }
    }
}

public struct CommandReport: Sendable, Equatable, Identifiable {
    public let id: UUID
    public let plan: WritePlan
    /// The fresh read used for the write (after confirmation).
    public let before: [UInt8]?
    public let after: [UInt8]?
    public let outcome: CommandOutcome
    public let sentAt: Date
}

/// A register read.
public struct RegisterRead: Sendable {
    public let address: Int
    public let count: Int
    /// Reply payload; sensitive register bytes are `2A` (`*`).
    public let bytes: [UInt8]
    public let registers: [DecodedRegister]
    public let latency: Duration
    public let receivedAt: Date
}

/// A frame received on a framed notify characteristic (already redacted).
public struct IncomingFrame: Sendable {
    public let characteristic: String
    /// Redacted frame (sensitive payload bytes are `2A`).
    public let frame: FiidoFrame
    public let identity: FrameIdentity
    /// Decoded registers (sensitive ones are `.hidden`). Empty unless the checksum is OK.
    public let registers: [DecodedRegister]
    public let receivedAt: Date
}

/// Round-trip times for register reads.
public struct LatencyStats: Sendable, Equatable {
    public private(set) var count = 0
    public private(set) var timeouts = 0
    public private(set) var last: Duration?
    public private(set) var min: Duration?
    public private(set) var max: Duration?
    private var total: Duration = .zero

    public init() {}

    public var mean: Duration? { count > 0 ? total / count : nil }

    mutating func record(_ d: Duration) {
        count += 1
        total += d
        last = d
        min = Swift.min(min ?? d, d)
        max = Swift.max(max ?? d, d)
    }

    mutating func recordTimeout() { timeouts += 1 }
}

/// Result of a register sweep.
public struct SweepResult: Sendable {
    /// Address → byte; nil = no reply, or sensitive (hidden).
    public let memory: [Int: UInt8?]
    public let registers: [DecodedRegister]
    /// Addresses that answered but that no register documents.
    public let undocumented: [Int]
    public let startedAt: Date
    public let duration: Duration
}

/// Events from a ``BikeConnection``.
public enum ConnectionUpdate: Sendable {
    case frame(IncomingFrame)
    case disconnected(error: String?)
}

/// Confirmation callback: return true to write. Called once per write, after the before-read.
public typealias ConfirmHandler = @Sendable (WritePlan) async -> Bool
