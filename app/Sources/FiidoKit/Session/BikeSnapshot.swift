import Foundation

/// Latest decoded value of every register seen, keyed by address.
///
/// Sensitive registers appear as ``RegisterValue/hidden`` with empty `raw`; their bytes are
/// never stored here.
public struct BikeSnapshot: Sendable {
    public private(set) var registers: [Int: DecodedRegister] = [:]
    public private(set) var updatedAt: [Int: Date] = [:]
    public private(set) var lastUpdate: Date?

    public init() {}

    mutating func apply(_ regs: [DecodedRegister], at date: Date) {
        for r in regs {
            registers[r.address] = r
            updatedAt[r.address] = date
        }
        if !regs.isEmpty { lastUpdate = date }
    }

    mutating func clear() { self = BikeSnapshot() }

    public subscript(name: String) -> DecodedRegister? { registers.values.first { $0.name == name } }
    public func value(_ name: String) -> RegisterValue? { self[name]?.value }
    public func number(_ name: String) -> Double? { value(name)?.doubleValue }

    /// Registers in address order.
    public var sorted: [DecodedRegister] { registers.keys.sorted().compactMap { registers[$0] } }

    // Convenience accessors for the dashboard (nil until read).
    public var speedKmh: Double? { number("speed_kmh") }
    public var batteryPercent: Double? { number("battery_pct") }
    public var assistLevel: Int? { number("assist_level").map { Int($0) } }
    public var odometerKm: Double? { number("odometer_km") }
    public var tripKm: Double? { number("trip_km") }
    public var maxSpeedKmh: Double? { number("max_speed_kmh") }
    public var averageSpeedKmh: Double? { number("avg_speed_kmh") }
    public var speedLimitKmh: Double? { number("speed_limit_kmh") }
    public var rideTimeSeconds: Double? { number("ride_time_s") }
    public var isPoweredOn: Bool? { value("state")?.flag("power_on") }
    public var isHeadlightOn: Bool? { value("state")?.flag("headlight") }
    /// 0x27 bit 5 as the bike reports it. FiidoKit never changes this bit except through the
    /// restricted rocket-mode commands.
    public var speedLimitFlag: Bool? { value("state")?.flag("speed_limit_flag") }
}

/// Time series of numeric registers for charts.
public struct TelemetryHistory: Sendable {
    public struct Sample: Sendable, Hashable {
        public let date: Date
        public let value: Double
    }

    /// Samples kept per series (oldest dropped first). 7200 = 5 h at the 2.5 s poll.
    public var capacity: Int
    public private(set) var series: [String: [Sample]] = [:]

    public init(capacity: Int = 7200) { self.capacity = capacity }

    public var names: [String] { series.keys.sorted() }
    public subscript(name: String) -> [Sample] { series[name] ?? [] }

    mutating func append(_ regs: [DecodedRegister], at date: Date) {
        for r in regs where !r.definition.isSensitive {
            guard r.definition.isNumeric || r.definition.enumLabels.isEmpty == false, let v = r.value.doubleValue else { continue }
            var s = series[r.name] ?? []
            s.append(Sample(date: date, value: v))
            if s.count > capacity { s.removeFirst(s.count - capacity) }
            series[r.name] = s
        }
    }

    mutating func clear() { series = [:] }
}
