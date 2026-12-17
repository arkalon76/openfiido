import Foundation
import Synchronization

/// Append-only JSONL session log, compatible with the scanner's `SessionLog`
/// (`scanner/src/fiidoscan/link.py`), so `fiidoscan analyze <file>` reads it.
///
/// Every line is `{"t": <unix time, 4 decimals>, "event": "<name>", ...fields}` written with
/// Python `json.dumps` spacing (`", "` and `": "`) and ASCII escapes. Events written by FiidoKit:
///
/// | event | fields |
/// |---|---|
/// | `connected` | `address`, `name` |
/// | `disconnected` | (`error`) |
/// | `gatt` | `services` (bleak-like tree) |
/// | `subscribe` / `subscribe_skipped` | `char` (, `reason`) |
/// | `tx` | `char`, `hex`, `reason` (`regread 0x27+1`, `cmd:light_on`, `rawwrite 0x26`) |
/// | `rx_chunk` | `char`, `size` (no bytes, like link.py) |
/// | `rx_dropped` | `char`, `size` (bytes that never formed a frame; no bytes) |
/// | `rx_unframed` | `char`, `size` (notification on a non-framed characteristic; no bytes) |
/// | `rx` | `char`, `hex`, `checksum_ok`, `frame{type,n,addr}`, `registers{}`, `redacted` (sensitive bytes and then the checksum as `2A`; bad-checksum frames: whole payload and checksum `2A`) |
/// | `adv` | first sighting of a Fiido device (others are not logged) |
/// | `read` | `char`, `hex` (GATT explorer reads) |
/// | `mark` | `label` |
/// | `register_dump` | `memory{"0x1c": v or null}` (sensitive = null) |
/// | `command` | `name`, `args`, `before`, `sent`, `after`, `result` (app addition) |
/// | `refused` | `what`, `reason` (app addition) |
/// | `timeout` | `addr`, `n` (app addition) |
/// | `late_reply` | `addr`, `n` (reply to a read that had already timed out; satisfies nothing) |
/// | `log_throttled` | `reason` (current session alone is over the retention cap; `rx_chunk` lines stop) |
///
/// Files: `~/Library/Application Support/OpenFiido/logs/yyyyMMdd-HHmmss-<kind>.jsonl`, one per
/// connection session (``startSession(kind:)``). A file that grows past ``maxFileBytes``
/// continues in `…-<kind>.2.jsonl`, `.3`, …. Files (and exports) are created with mode 0600;
/// the directory is set to 0700 on every open.
///
/// Retention: whenever a file is opened (a session's first file and every rotation), older
/// `.jsonl` files are moved to the Trash (never deleted; the owner keeps all data) until at
/// most ``maxFiles`` (1000) remain and they total at most ``maxTotalBytes`` (5 GB), oldest
/// first. The current session's files are never moved. If the current session alone is over
/// the cap, `rx_chunk` lines stop and one `log_throttled` event is written; every other
/// event is still logged.
///
/// Thread-safe (a `Mutex`); writing is synchronous so the log is complete if the app crashes.
public final class SessionLog: Sendable {
    public static var defaultDirectory: URL {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSHomeDirectory()).appendingPathComponent("Library/Application Support")
        return base.appendingPathComponent("OpenFiido/logs", isDirectory: true)
    }

    struct State: ~Copyable {
        var handle: FileHandle?
        var url: URL?
        var files: [URL] = []
        var stem: String?
        var part = 1
        var bytes = 0
        var recent: [String] = []
        var count = 0
        /// Bytes in this session's earlier (rotated) parts.
        var closedBytes = 0
        var throttled = false
    }

    /// nil = memory only (nothing on disk).
    public let directory: URL?
    public let maxFileBytes: Int
    public let recentLimit: Int
    /// Retention: newest files kept (see the type's documentation).
    public let maxFiles: Int
    /// Retention: total bytes kept.
    public let maxTotalBytes: Int
    private let state = Mutex(State())
    private let clock: @Sendable () -> Date
    private let trash: @Sendable (URL) throws -> Void

    /// Moves a file to the user's Trash (the default way old logs leave the directory).
    public static let moveToTrash: @Sendable (URL) throws -> Void = { url in
        try FileManager.default.trashItem(at: url, resultingItemURL: nil)
    }

    /// - Parameter trash: how a pruned file leaves the directory (default: the Trash). If it
    ///   throws, the file is kept.
    public init(directory: URL? = SessionLog.defaultDirectory, maxFileBytes: Int = 64 << 20, recentLimit: Int = 2000,
                maxFiles: Int = 1000, maxTotalBytes: Int = 5 << 30,
                trash: @escaping @Sendable (URL) throws -> Void = SessionLog.moveToTrash,
                clock: @escaping @Sendable () -> Date = { Date() }) {
        self.directory = directory
        self.maxFileBytes = maxFileBytes
        self.recentLimit = recentLimit
        self.maxFiles = max(1, maxFiles)
        self.maxTotalBytes = maxTotalBytes
        self.trash = trash
        self.clock = clock
    }

    /// True once the current session alone is over the retention cap (`rx_chunk` lines stop).
    public var isThrottled: Bool { state.withLock { $0.throttled } }

    /// A log that only keeps recent lines in memory.
    public static func inMemory() -> SessionLog { SessionLog(directory: nil) }

    /// The file being written (nil before the first record or for an in-memory log).
    public var currentFile: URL? { state.withLock { $0.url } }
    /// All files of the current session (parts after rotation).
    public var sessionFiles: [URL] { state.withLock { $0.files } }
    /// The last ``recentLimit`` lines, oldest first (for a live log view).
    public var recentLines: [String] { state.withLock { $0.recent } }
    public var recordCount: Int { state.withLock { $0.count } }

    /// Starts a new session file (closes the current one). Called on every connection.
    public func startSession(kind: String) {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "yyyyMMdd-HHmmss"
        let safeKind = kind.filter { $0.isLetter || $0.isNumber || $0 == "-" || $0 == "_" }
        let stem = "\(f.string(from: clock()))-\(safeKind.isEmpty ? "session" : safeKind)"
        state.withLock { s in
            try? s.handle?.close()
            s.handle = nil
            s.url = nil
            s.files = []
            s.stem = stem
            s.part = 1
            s.bytes = 0
            s.closedBytes = 0
            s.throttled = false
        }
    }

    /// Writes one record. Field order is kept.
    public func write(_ event: String, _ fields: [(String, JSONValue)] = []) {
        let t = (clock().timeIntervalSince1970 * 10000).rounded() / 10000
        let rec = JSONValue.object([("t", .double(t)), ("event", .string(event))] + fields)
        let line = rec.serialized()
        state.withLock { s in
            s.count += 1
            s.recent.append(line)
            if s.recent.count > recentLimit { s.recent.removeFirst(s.recent.count - recentLimit) }
            guard let dir = directory else { return }
            if s.throttled, event == "rx_chunk" { return }
            let data = Data((line + "\n").utf8)
            if s.handle == nil || s.bytes + data.count > maxFileBytes && s.bytes > 0 {
                open(&s, dir: dir, rotating: s.handle != nil)
            }
            if !s.throttled, s.closedBytes + s.bytes + data.count > maxTotalBytes || s.files.count > maxFiles {
                s.throttled = true
                let note = JSONValue.object([("t", .double(t)), ("event", .string("log_throttled")),
                                             ("reason", .string("current session is over the retention cap; rx_chunk lines stop"))]).serialized()
                append(&s, Data((note + "\n").utf8))
                if event == "rx_chunk" { return }
            }
            append(&s, data)
        }
    }

    private func append(_ s: inout State, _ data: Data) {
        guard let h = s.handle else { return }
        do {
            try h.write(contentsOf: data)
            s.bytes += data.count
        } catch {
            try? h.close()
            s.handle = nil
        }
    }

    public func write(_ event: String, _ fields: KeyValuePairs<String, JSONValue>) {
        write(event, fields.map { ($0.key, $0.value) })
    }

    /// A user marker (`mark` event), e.g. "pressed horn". `fiidoscan analyze` diffs frames around markers.
    public func mark(_ label: String) {
        write("mark", [("label", .string(label))])
    }

    public func close() {
        state.withLock { s in
            try? s.handle?.close()
            s.handle = nil
        }
    }

    private func open(_ s: inout State, dir: URL, rotating: Bool) {
        try? s.handle?.close()
        s.handle = nil
        if s.stem == nil {
            let f = DateFormatter()
            f.locale = Locale(identifier: "en_US_POSIX")
            f.dateFormat = "yyyyMMdd-HHmmss"
            s.stem = "\(f.string(from: clock()))-session"
        }
        if rotating {
            s.part += 1
            s.closedBytes += s.bytes
        }
        let name = s.part == 1 ? "\(s.stem!).jsonl" : "\(s.stem!).\(s.part).jsonl"
        let url = dir.appendingPathComponent(name)
        let fm = FileManager.default
        do {
            if !fm.fileExists(atPath: dir.path) {
                try fm.createDirectory(at: dir, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
            }
            try? fm.setAttributes([.posixPermissions: 0o700], ofItemAtPath: dir.path)
            if !fm.fileExists(atPath: url.path) {
                guard fm.createFile(atPath: url.path, contents: nil, attributes: [.posixPermissions: 0o600]) else {
                    s.handle = nil
                    return
                }
            }
            try? fm.setAttributes([.posixPermissions: 0o600], ofItemAtPath: url.path)
            let h = try FileHandle(forWritingTo: url)
            try h.seekToEnd()
            s.handle = h
            s.url = url
            s.bytes = Int((try? FileManager.default.attributesOfItem(atPath: url.path)[.size] as? Int) ?? 0)
            if !s.files.contains(url) { s.files.append(url) }
            prune(dir: dir, keep: Set(s.files))
        } catch {
            s.handle = nil
        }
    }

    /// Moves the oldest `.jsonl` files beyond ``maxFiles`` / ``maxTotalBytes`` to the Trash,
    /// never `keep`. A file that cannot be trashed is left in place.
    private func prune(dir: URL, keep: Set<URL>) {
        let fm = FileManager.default
        let keepPaths = Set(keep.map { $0.standardizedFileURL.path })
        let all = Self.logFiles(in: dir) // newest first
        var count = 0, total = 0, full = false
        for f in all {
            let size = (try? fm.attributesOfItem(atPath: f.path)[.size] as? Int) ?? 0
            if keepPaths.contains(f.standardizedFileURL.path) {
                count += 1
                total += size
                continue
            }
            if full || count + 1 > maxFiles || total + size > maxTotalBytes {
                full = true // everything older goes too
                try? trash(f)
            } else {
                count += 1
                total += size
            }
        }
    }
}

// MARK: - Export

extension SessionLog {
    /// Log files in a directory, newest first.
    public static func logFiles(in directory: URL = defaultDirectory) -> [URL] {
        let urls = (try? FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil)) ?? []
        return urls.filter { $0.pathExtension == "jsonl" }.sorted { $0.lastPathComponent > $1.lastPathComponent }
    }

    /// Concatenates JSONL files (already redacted) into one file.
    public static func exportJSONL(_ files: [URL], to out: URL) throws {
        var data = Data()
        for f in files {
            var d = try Data(contentsOf: f)
            if let last = d.last, last != 0x0A { d.append(0x0A) }
            data.append(d)
        }
        try writePrivate(data, to: out)
    }

    /// Writes `data` to `url` as a 0600 file.
    static func writePrivate(_ data: Data, to url: URL) throws {
        let fm = FileManager.default
        if fm.fileExists(atPath: url.path) { try fm.removeItem(at: url) }
        guard fm.createFile(atPath: url.path, contents: nil, attributes: [.posixPermissions: 0o600]) else {
            throw CocoaError(.fileWriteUnknown, userInfo: [NSFilePathErrorKey: url.path])
        }
        let h = try FileHandle(forWritingTo: url)
        defer { try? h.close() }
        try h.write(contentsOf: data)
    }

    /// CSV of decoded values: one row per register value in each `rx`, plus marks and commands.
    /// Columns: `t,time,event,address,register,value,unit,raw`. Sensitive registers are `<hidden>`.
    public static func exportCSV(_ files: [URL], definition: ProtocolDefinition, to out: URL) throws {
        var lines: [String] = []
        for f in files {
            lines += try String(contentsOf: f, encoding: .utf8).split(separator: "\n").map(String.init)
        }
        try writePrivate(Data(csv(lines: lines, definition: definition).utf8), to: out)
    }

    /// CSV text from JSONL lines (see ``exportCSV(_:definition:to:)``).
    public static func csv(lines: [String], definition: ProtocolDefinition) -> String {
        var rows = ["t,time,event,address,register,value,unit,raw"]
        let iso = ISO8601DateFormatter()
        iso.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        func row(_ cells: [String]) { rows.append(cells.map(csvEscape).joined(separator: ",")) }
        for line in lines where !line.trimmingCharacters(in: .whitespaces).isEmpty {
            guard let rec = try? JSONValue.parse(line), let t = rec["t"]?.doubleValue, let ev = rec["event"]?.stringValue else { continue }
            let ts = JSONValue.formatDouble(t), time = iso.string(from: Date(timeIntervalSince1970: t))
            switch ev {
            case "rx":
                guard let regs = rec["registers"]?.objectPairs else { continue }
                let bytes = rec["hex"]?.stringValue.flatMap(Hex.bytes) ?? []
                let start = rec["frame"]?["addr"]?.intValue ?? -1
                let off = definition.framing.headerLength
                for (name, v) in regs {
                    let r = definition.register(named: name)
                    var raw = ""
                    if let r, start >= 0, !r.isSensitive {
                        let i = off + r.address - start
                        if i >= off, i + r.size <= bytes.count - 1 { raw = Hex.string(bytes[i ..< i + r.size]) }
                    }
                    let value: String
                    if r?.isSensitive == true { value = "<hidden>" } else if let o = v.objectPairs {
                        value = o.first { $0.0 == "raw" }?.1.stringValue ?? v.serialized()
                    } else { value = v.textValue ?? v.serialized() }
                    row([ts, time, "rx", r.map { Hex.address($0.address) } ?? "", name, value, r?.unit ?? "", raw])
                }
            case "mark":
                row([ts, time, "mark", "", "", rec["label"]?.textValue ?? "", "", ""])
            case "command":
                row([ts, time, "command", rec["addr"]?.textValue ?? "", rec["name"]?.textValue ?? "", rec["result"]?.textValue ?? "", "", rec["sent"]?.textValue ?? ""])
            case "tx":
                let reason = rec["reason"]?.textValue ?? ""
                row([ts, time, "tx", "", reason, "", "", rec["hex"]?.textValue ?? ""])
            case "connected", "disconnected", "refused", "timeout":
                row([ts, time, ev, "", "", rec["reason"]?.textValue ?? rec["name"]?.textValue ?? rec["error"]?.textValue ?? "", "", ""])
            default:
                continue
            }
        }
        return rows.joined(separator: "\n") + "\n"
    }

    /// Quotes a cell, and prefixes cells that a spreadsheet would run as a formula
    /// (`= + - @`, tab, CR) with `'`. Plain numbers such as `-3.5` are left as they are.
    static func csvEscape(_ s: String) -> String {
        var s = s
        if let c = s.first, "=+-@\t\r".contains(c), s.wholeMatch(of: /-?[0-9]+(\.[0-9]+)?/) == nil {
            s = "'" + s
        }
        guard s.contains(where: { $0 == "," || $0 == "\"" || $0 == "\n" || $0 == "\r" }) else { return s }
        return "\"" + s.replacingOccurrences(of: "\"", with: "\"\"") + "\""
    }
}
