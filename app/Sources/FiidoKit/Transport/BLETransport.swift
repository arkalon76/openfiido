import Foundation

/// GATT characteristic properties.
public struct GATTProperties: OptionSet, Sendable, Hashable {
    public let rawValue: UInt16
    public init(rawValue: UInt16) { self.rawValue = rawValue }
    public static let broadcast = GATTProperties(rawValue: 1 << 0)
    public static let read = GATTProperties(rawValue: 1 << 1)
    public static let writeWithoutResponse = GATTProperties(rawValue: 1 << 2)
    public static let write = GATTProperties(rawValue: 1 << 3)
    public static let notify = GATTProperties(rawValue: 1 << 4)
    public static let indicate = GATTProperties(rawValue: 1 << 5)
    public static let authenticatedSignedWrites = GATTProperties(rawValue: 1 << 6)
    public static let extendedProperties = GATTProperties(rawValue: 1 << 7)

    /// Names as bleak prints them (`read`, `write-without-response`, …), for logs.
    public var names: [String] {
        var out: [String] = []
        if contains(.broadcast) { out.append("broadcast") }
        if contains(.read) { out.append("read") }
        if contains(.writeWithoutResponse) { out.append("write-without-response") }
        if contains(.write) { out.append("write") }
        if contains(.notify) { out.append("notify") }
        if contains(.indicate) { out.append("indicate") }
        if contains(.authenticatedSignedWrites) { out.append("authenticated-signed-writes") }
        if contains(.extendedProperties) { out.append("extended-properties") }
        return out
    }

    public init(names: [String]) {
        var p: GATTProperties = []
        for n in names {
            switch n.lowercased() {
            case "broadcast": p.insert(.broadcast)
            case "read": p.insert(.read)
            case "write-without-response", "write_without_response": p.insert(.writeWithoutResponse)
            case "write": p.insert(.write)
            case "notify": p.insert(.notify)
            case "indicate": p.insert(.indicate)
            default: break
            }
        }
        self = p
    }
}

/// A discovered characteristic. `value` is filled by the GATT explorer for readable,
/// non-closed characteristics only.
public struct GATTCharacteristic: Sendable, Hashable, Identifiable {
    public var id: String { service + "/" + uuid }
    public let uuid: String
    public let service: String
    public let properties: GATTProperties
    /// In a deny list (DFU/OTA): never written, never subscribed, not read by the explorer.
    public let isClosed: Bool
    public var value: [UInt8]?
    public var readError: String?

    public init(uuid: String, service: String, properties: GATTProperties, isClosed: Bool, value: [UInt8]? = nil, readError: String? = nil) {
        self.uuid = BLEUUID.normalize(uuid)
        self.service = BLEUUID.normalize(service)
        self.properties = properties
        self.isClosed = isClosed
        self.value = value
        self.readError = readError
    }

    /// Printable form of `value` when it is mostly text.
    public var textValue: String? {
        guard let v = value, !v.isEmpty, v.allSatisfy({ (0x20 ..< 0x7F).contains($0) || $0 == 0 }) else { return nil }
        return String(decoding: v.prefix { $0 != 0 }, as: UTF8.self)
    }
}

public struct GATTService: Sendable, Hashable, Identifiable {
    public var id: String { uuid }
    public let uuid: String
    public let isClosed: Bool
    public var characteristics: [GATTCharacteristic]

    public init(uuid: String, isClosed: Bool, characteristics: [GATTCharacteristic]) {
        self.uuid = BLEUUID.normalize(uuid)
        self.isClosed = isClosed
        self.characteristics = characteristics
    }
}

/// One advertisement seen while scanning.
public struct DiscoveredDevice: Sendable, Hashable, Identifiable {
    /// Transport-specific identifier (CoreBluetooth peripheral UUID; "mock" for the simulator).
    public let id: String
    public let name: String?
    public let rssi: Int
    public let advertisedServices: [String]
    public let manufacturerData: [UInt8]?
    /// Matches the protocol's `device:` section (name pattern or advertised service).
    public var isFiido: Bool
    public let lastSeen: Date

    public init(id: String, name: String?, rssi: Int, advertisedServices: [String], manufacturerData: [UInt8]?, isFiido: Bool = false, lastSeen: Date = Date()) {
        self.id = id
        self.name = name
        self.rssi = rssi
        self.advertisedServices = advertisedServices.map(BLEUUID.normalize)
        self.manufacturerData = manufacturerData
        self.isFiido = isFiido
        self.lastSeen = lastSeen
    }
}

/// Bluetooth adapter state.
public enum BluetoothState: String, Sendable {
    case unknown, resetting, unsupported, unauthorized, poweredOff, poweredOn
}

/// Events from a connected link.
public enum LinkEvent: Sendable {
    /// A notification chunk on a subscribed characteristic.
    case notification(characteristic: String, bytes: [UInt8])
    /// The link dropped (nil error = we asked for it).
    case disconnected(error: String?)
}

/// What FiidoKit needs from a BLE stack. ``CoreBluetoothTransport`` is the real one,
/// ``SimulatedBike`` the mock. Both refuse writes/subscriptions on the built-in deny
/// lists themselves, as a second line of defence behind ``BikeConnection``.
///
/// One connection at a time.
public protocol BLETransport: AnyObject, Sendable {
    /// Waits for the adapter to be powered on (throws if unauthorized/unsupported).
    func waitUntilReady() async throws -> BluetoothState
    /// Starts scanning. Each advertisement is yielded; the scan stops when the stream's
    /// consumer stops iterating (or ``stopScan()``). `services` filters at the OS level when given.
    func scan(services: [String]?) -> AsyncStream<DiscoveredDevice>
    func stopScan() async
    /// Connects, discovers services and characteristics, and returns them with a stream of link events.
    func connect(deviceID: String) async throws -> (services: [GATTService], events: AsyncStream<LinkEvent>)
    /// Enables notifications (writes the CCCD). Refused on deny-listed characteristics.
    func setNotify(_ enabled: Bool, characteristic: String, service: String) async throws
    /// Writes a value. Refused on deny-listed characteristics and read-only services.
    func write(_ bytes: [UInt8], characteristic: String, service: String, withResponse: Bool) async throws
    /// Reads a characteristic value.
    func read(characteristic: String, service: String) async throws -> [UInt8]
    func disconnect() async
}
