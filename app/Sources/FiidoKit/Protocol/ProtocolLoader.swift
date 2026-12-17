import Foundation
import Synchronization

/// Loads the protocol definition.
///
/// - The app ships `fiido.json`, generated from `protocol/fiido.yaml` by `app/build.sh`.
/// - "Reload protocol" accepts a `.json` file, or a `.yaml`/`.yml` file. YAML is converted by
///   pyyaml in the scanner's uv environment, and only in a scanner directory that is fixed:
///   `OPENFIIDO_SCANNER_DIR`, or the `scanner/` next to the sources FiidoKit was built from.
///   It never picks a uv project based on where the input file is (`uv run --project` runs that
///   project's build backend). There is no fallback: if the conversion fails, the load fails
///   with the reason. Convert by hand with
///   `cd scanner && uv run python ../app/Support/yaml2json.py ../protocol/fiido.yaml out.json`.
/// - Files larger than ``maxFileBytes`` or nested deeper than ``JSONValue/maxDepth`` are refused.
/// - Whatever the file says, the built-in safety floors apply (``SafetyFloors``).
public enum ProtocolLoader {
    /// Largest protocol file accepted (YAML or JSON). fiido.json is about 60 KB.
    public static let maxFileBytes = 2 << 20

    /// The definition bundled with the app.
    public static func bundled() throws -> ProtocolDefinition {
        guard let url = bundledURL() else { throw ProtocolError.invalid("fiido.json is missing from the app bundle (run app/build.sh)") }
        let def = try load(contentsOf: url)
        return def.markedBundled()
    }

    public static func bundledURL() -> URL? {
        // build.sh copies fiido.json straight into Contents/Resources.
        if let u = Bundle.main.url(forResource: "fiido", withExtension: "json") { return u }
        // SwiftPM resource bundle (swift run / swift test). Probe before touching Bundle.module,
        // whose accessor traps when the bundle is missing.
        let name = "OpenFiido_FiidoKit.bundle"
        var candidates: [URL] = [Bundle.main.bundleURL.appendingPathComponent(name)]
        if let r = Bundle.main.resourceURL { candidates.append(r.appendingPathComponent(name)) }
        for b in Bundle.allBundles { candidates.append(b.bundleURL.deletingLastPathComponent().appendingPathComponent(name)) }
        for c in candidates where FileManager.default.fileExists(atPath: c.path) {
            if let b = Bundle(url: c), let u = b.url(forResource: "fiido", withExtension: "json") { return u }
        }
        return Bundle.module.url(forResource: "fiido", withExtension: "json")
    }

    /// Load a `.json` or `.yaml`/`.yml` protocol file.
    public static func load(contentsOf url: URL) throws -> ProtocolDefinition {
        try checkSize(url)
        let ext = url.pathExtension.lowercased()
        let data: Data
        if ext == "yaml" || ext == "yml" {
            data = try YAMLConverter.convert(url)
        } else {
            data = try Data(contentsOf: url)
        }
        return try load(jsonData: data, source: url)
    }

    public static func load(jsonData: Data, source: URL? = nil) throws -> ProtocolDefinition {
        guard jsonData.count <= maxFileBytes else {
            throw ProtocolError.invalid("file is \(jsonData.count) bytes; the limit is \(maxFileBytes)")
        }
        let json: JSONValue
        do { json = try JSONValue.parse(jsonData) } catch { throw ProtocolError.invalid("\(error)") }
        return try ProtocolDefinition(json: json, source: source)
    }

    static func checkSize(_ url: URL) throws {
        let size = (try? FileManager.default.attributesOfItem(atPath: url.path)[.size] as? Int) ?? 0
        guard size <= maxFileBytes else {
            throw ProtocolError.invalid("\(url.lastPathComponent) is \(size) bytes; the limit is \(maxFileBytes)")
        }
    }
}

/// YAML → JSON through pyyaml, so YAML semantics (hex keys like `0x27` becoming ints)
/// are exactly the scanner's.
public enum YAMLConverter {
    /// Same conversion as `app/Support/yaml2json.py`.
    static let script = "import sys,json,yaml; json.dump(yaml.safe_load(open(sys.argv[1])), sys.stdout, indent=1, default=str)"

    /// The scanner directory whose uv environment converts YAML: `OPENFIIDO_SCANNER_DIR`, else
    /// the `scanner/` of the source tree this file was compiled from. Never derived from the
    /// input file's location.
    public static var scannerDirectory: URL? {
        var candidates: [URL] = []
        if let env = ProcessInfo.processInfo.environment["OPENFIIDO_SCANNER_DIR"], !env.isEmpty {
            candidates.append(URL(fileURLWithPath: env))
        } else {
            // <root>/app/Sources/FiidoKit/Protocol/ProtocolLoader.swift → <root>/scanner
            var u = URL(fileURLWithPath: #filePath)
            for _ in 0 ..< 5 { u = u.deletingLastPathComponent() }
            candidates.append(u.appendingPathComponent("scanner"))
        }
        return candidates.first { isScanner($0) }
    }

    static func isScanner(_ dir: URL) -> Bool {
        guard let toml = try? String(contentsOf: dir.appendingPathComponent("pyproject.toml"), encoding: .utf8) else { return false }
        return toml.contains("name = \"fiidoscan\"")
    }

    public static func convert(_ yaml: URL) throws -> Data {
        try ProtocolLoader.checkSize(yaml)
        guard let scanner = scannerDirectory else {
            throw ProtocolError.conversionUnavailable(
                "no scanner environment (set OPENFIIDO_SCANNER_DIR to the scanner/ directory). "
                    + "Or convert by hand: `cd scanner && uv run python ../app/Support/yaml2json.py <file.yaml> <file.json>` and load the JSON.")
        }
        guard let uv = findExecutable("uv") else {
            throw ProtocolError.conversionUnavailable("uv is not installed. Convert the YAML to JSON by hand (app/Support/yaml2json.py) and load the JSON.")
        }
        // -I: isolated mode, so nothing next to the YAML file or in the working directory is imported.
        return try run(uv, ["run", "--quiet", "--frozen", "--project", scanner.path, "python", "-I", "-c", script, yaml.path],
                       cwd: scanner, limit: ProtocolLoader.maxFileBytes, timeout: timeout)
    }

    /// Longest a conversion may run before it is killed.
    public static let timeout: TimeInterval = 10

    static func findExecutable(_ name: String) -> URL? {
        let home = FileManager.default.homeDirectoryForCurrentUser.path
        var dirs = (ProcessInfo.processInfo.environment["PATH"] ?? "").split(separator: ":").map(String.init)
        dirs += ["/opt/homebrew/bin", "/usr/local/bin", "\(home)/.local/bin", "\(home)/.cargo/bin"]
        for d in dirs where d.hasPrefix("/") { // absolute PATH entries only
            let p = (d as NSString).appendingPathComponent(name)
            if FileManager.default.isExecutableFile(atPath: p) { return URL(fileURLWithPath: p) }
        }
        return nil
    }

    /// Output collected from a pipe by a reader thread.
    final class Sink: Sendable {
        let data = Mutex(Data())
        let overflow = Mutex(false)
    }

    /// Runs `exe`, reading stdout in chunks. Past `limit` bytes of stdout, or after `timeout`
    /// seconds, the process is killed and the run fails. stderr is kept up to 64 KB.
    static func run(_ exe: URL, _ args: [String], cwd: URL, limit: Int, timeout: TimeInterval) throws -> Data {
        let p = Process()
        p.executableURL = exe
        p.currentDirectoryURL = cwd
        p.arguments = args
        p.standardInput = FileHandle.nullDevice
        let out = Pipe(), err = Pipe()
        p.standardOutput = out
        p.standardError = err
        try p.run()
        let pid = p.processIdentifier
        let outSink = Sink(), errSink = Sink()
        let group = DispatchGroup()
        func drain(_ h: FileHandle, _ sink: Sink, cap: Int, killOnOverflow: Bool) {
            group.enter()
            DispatchQueue.global(qos: .userInitiated).async {
                defer { group.leave() }
                while true {
                    let chunk = h.availableData
                    if chunk.isEmpty { return }
                    let over = sink.data.withLock { d -> Bool in
                        if d.count + chunk.count > cap { return true }
                        d.append(chunk)
                        return false
                    }
                    if over {
                        sink.overflow.withLock { $0 = true }
                        if killOnOverflow {
                            kill(pid, SIGKILL)
                            return
                        }
                    }
                }
            }
        }
        drain(out.fileHandleForReading, outSink, cap: limit, killOnOverflow: true)
        drain(err.fileHandleForReading, errSink, cap: 64 << 10, killOnOverflow: false)
        var timedOut = false
        if group.wait(timeout: .now() + timeout) == .timedOut {
            timedOut = true
            kill(pid, SIGKILL)
            // A grandchild may still hold the pipes; don't wait for it forever.
            _ = group.wait(timeout: .now() + 1)
        }
        p.waitUntilExit()
        if timedOut { throw ProtocolError.conversionFailed("conversion took longer than \(Int(timeout)) s; stopped") }
        if outSink.overflow.withLock({ $0 }) {
            throw ProtocolError.conversionFailed("converted JSON is larger than \(limit) bytes; stopped")
        }
        guard p.terminationStatus == 0 else {
            let e = errSink.data.withLock { $0 }
            throw ProtocolError.conversionFailed(String(decoding: e, as: UTF8.self).trimmingCharacters(in: .whitespacesAndNewlines))
        }
        return outSink.data.withLock { $0 }
    }
}
