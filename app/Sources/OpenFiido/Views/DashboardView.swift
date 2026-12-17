import Foundation
import Charts
import FiidoKit
import SwiftUI

enum ChartWindow: String, CaseIterable, Identifiable {
    case oneMinute = "1 min", fiveMinutes = "5 min", thirtyMinutes = "30 min", all = "All"
    var id: String { rawValue }
    var seconds: TimeInterval? {
        switch self {
        case .oneMinute: 60
        case .fiveMinutes: 300
        case .thirtyMinutes: 1800
        case .all: nil
        }
    }
}

struct DashboardView: View {
    @Environment(FiidoSession.self) private var session
    @Environment(AppModel.self) private var model
    @State private var window: ChartWindow = .fiveMinutes
    @State private var extraSeries = "battery_voltage_v"

    var body: some View {
        TimelineView(.periodic(from: .now, by: 1)) { ctx in
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    HStack(alignment: .firstTextBaseline) {
                        PaneHeader(title: "Dashboard", subtitle: session.connectionState.isConnected ? nil : "Not connected. Values below are from the last session.")
                        Spacer()
                    }
                    PollerPanel(now: ctx.date)
                    TilesGrid(now: ctx.date)
                    chartsSection(now: ctx.date)
                }
                .padding(20)
            }
        }
        .onAppear { if session.history[extraSeries].isEmpty, let first = otherSeries.first { extraSeries = first } }
    }

    private var otherSeries: [String] {
        session.history.names.filter { $0 != "speed_kmh" && $0 != "battery_pct" }
    }

    @ViewBuilder
    private func chartsSection(now: Date) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Text("History").font(.headline)
                Picker("Window", selection: $window) {
                    ForEach(ChartWindow.allCases) { Text($0.rawValue).tag($0) }
                }
                .pickerStyle(.segmented).frame(width: 260).labelsHidden()
                Spacer()
                Text("\(session.history.names.count) series · \(model.markers.markers.count) markers (yellow lines)")
                    .font(.caption).foregroundStyle(.secondary)
            }
            LazyVGrid(columns: [GridItem(.adaptive(minimum: 420), spacing: 12)], spacing: 12) {
                SeriesChart(session: session, name: "speed_kmh", title: "Speed", window: window, now: now, markers: model.markers.markers, color: .blue)
                SeriesChart(session: session, name: "battery_pct", title: "Battery", window: window, now: now, markers: model.markers.markers, color: .green)
                VStack(alignment: .leading, spacing: 4) {
                    Picker("Series", selection: $extraSeries) {
                        ForEach(otherSeries, id: \.self) { Text($0).tag($0) }
                    }
                    .frame(maxWidth: 260)
                    SeriesChart(session: session, name: extraSeries, title: extraSeries, window: window, now: now, markers: model.markers.markers, color: .orange)
                }
            }
        }
    }
}

// MARK: - Poller

struct PollerPanel: View {
    @Environment(FiidoSession.self) private var session
    @Environment(AppModel.self) private var model
    let now: Date

    private static let intervals: [Duration] = [.milliseconds(250), .milliseconds(500), .seconds(1), .milliseconds(2500), .seconds(5), .seconds(10)]

    var body: some View {
        @Bindable var session = session
        GroupBox {
            VStack(alignment: .leading, spacing: 10) {
                HStack(spacing: 14) {
                    Button { model.togglePolling() } label: {
                        Label(session.isPolling ? "Stop" : "Start", systemImage: session.isPolling ? "stop.fill" : "play.fill")
                    }
                    .disabled(!session.connectionState.isConnected)
                    Picker("Mode", selection: $session.pollerConfiguration.mode) {
                        Text("Poll set (official)").tag(PollerConfiguration.Mode.officialPollSet)
                        Text("Full sweep").tag(PollerConfiguration.Mode.fullSweep)
                        Text("Poll set + periodic sweep").tag(PollerConfiguration.Mode.pollWithPeriodicSweep)
                    }
                    .frame(width: 330)
                    Picker("Interval", selection: $session.pollerConfiguration.interval) {
                        ForEach(Self.intervals, id: \.self) { Text($0.shortText).tag($0) }
                    }
                    .frame(width: 150)
                    Spacer()
                    Button { model.sweep() } label: { Label("Sweep once", systemImage: "waveform.path.ecg") }
                        .disabled(!session.connectionState.isConnected || session.sweepProgress != nil)
                    if let p = session.sweepProgress { ProgressView(value: p).frame(width: 80) }
                }
                Divider()
                HStack(spacing: 22) {
                    stat("Poll rate", String(format: "%.1f frames/s", rate))
                    stat("Latency last", session.latency.last?.millisecondsText ?? "–")
                    stat("mean", session.latency.mean?.millisecondsText ?? "–")
                    stat("min / max", "\(session.latency.min?.millisecondsText ?? "–") / \(session.latency.max?.millisecondsText ?? "–")")
                    stat("Reads", "\(session.latency.count)")
                    stat("Timeouts", "\(session.latency.timeouts)", warn: session.latency.timeouts > 0)
                    Spacer()
                    if let last = session.snapshot.lastUpdate {
                        stat("Last data", "\(Int(now.timeIntervalSince(last))) s ago")
                    }
                }
            }
            .padding(4)
        }
    }

    /// Frames received per second over the last 10 s.
    private var rate: Double {
        let cutoff = now.addingTimeInterval(-10)
        let n = session.recentFrames.reversed().prefix { $0.receivedAt >= cutoff }.count
        return Double(n) / 10
    }

    private func stat(_ label: String, _ value: String, warn: Bool = false) -> some View {
        VStack(alignment: .leading, spacing: 1) {
            Text(label).font(.caption).foregroundStyle(.secondary)
            Text(value).font(.system(.callout, design: .monospaced)).foregroundStyle(warn ? .orange : .primary)
        }
    }
}

// MARK: - Tiles

private struct TileSpec: Identifiable {
    enum Kind { case number(Int), time, label }
    let id: String
    let title: String
    let register: String
    var kind: Kind = .number(1)
    var emphasis = false
}

struct TilesGrid: View {
    @Environment(FiidoSession.self) private var session
    let now: Date

    // A small, curated layout. Every entry is looked up by register name in the loaded protocol;
    // entries that do not exist there are simply left out.
    private let specs: [TileSpec] = [
        TileSpec(id: "speed", title: "Speed", register: "speed_kmh", kind: .number(1), emphasis: true),
        TileSpec(id: "battery", title: "Battery", register: "battery_pct", kind: .number(0), emphasis: true),
        TileSpec(id: "limit", title: "Speed limit", register: "speed_limit_kmh", kind: .number(0)),
        TileSpec(id: "odo", title: "Odometer", register: "odometer_km"),
        TileSpec(id: "trip", title: "Trip", register: "trip_km"),
        TileSpec(id: "ride", title: "Ride time", register: "ride_time_s", kind: .time),
        TileSpec(id: "max", title: "Max speed", register: "max_speed_kmh"),
        TileSpec(id: "avg", title: "Average speed", register: "avg_speed_kmh"),
        TileSpec(id: "energy", title: "Ride energy", register: "ride_energy_wh"),
        TileSpec(id: "total", title: "Total energy", register: "total_energy_wh"),
        TileSpec(id: "mtemp", title: "Motor temp", register: "motor_temp_c", kind: .number(0)),
        TileSpec(id: "ctemp", title: "Controller temp", register: "ctrl_temp_c", kind: .number(0)),
        TileSpec(id: "bv", title: "Battery voltage", register: "battery_voltage_v"),
        TileSpec(id: "ba", title: "Battery current", register: "battery_current_a"),
        TileSpec(id: "cv", title: "Controller current", register: "ctrl_current_a"),
        TileSpec(id: "torque", title: "Crank torque", register: "crank_torque_nm"),
        TileSpec(id: "rpm", title: "Crank rpm", register: "crank_rpm", kind: .number(0)),
        TileSpec(id: "rated", title: "Motor rated power", register: "motor_rated_power_w", kind: .number(0)),
    ]

    private let flags: [(String, String)] = [
        ("Power", "power_on"), ("Headlight", "headlight"), ("Speed-limit flag", "speed_limit_flag"), ("Cruise", "cruise"),
        ("Throttle off", "throttle_disabled"), ("Brake", "brake"), ("Charging", "charging"),
    ]

    var body: some View {
        LazyVGrid(columns: [GridItem(.adaptive(minimum: 175), spacing: 12)], spacing: 12) {
            ForEach(specs.prefix(2)) { tile($0) }
            assistTile
            derivedPowerTile
            ForEach(specs.dropFirst(2)) { tile($0) }
            ForEach(flags, id: \.1) { flagTile(title: $0.0, bit: $0.1) }
        }
        // Greyed out while disconnected: the values are from the last session.
        .opacity(session.connectionState.isConnected ? 1 : 0.45)
        .saturation(session.connectionState.isConnected ? 1 : 0)
        .accessibilityHint(session.connectionState.isConnected ? "" : "Not connected; values are from the last session")
    }

    private func stale(_ addr: Int) -> Bool {
        guard let t = session.snapshot.updatedAt[addr] else { return false }
        return now.timeIntervalSince(t) > 15
    }

    @ViewBuilder
    private func tile(_ s: TileSpec) -> some View {
        if let def = session.definition.register(named: s.register) {
            let reg = session.snapshot.registers[def.address]
            Tile(title: s.title, value: text(reg, s.kind), unit: s.kind.isTime ? nil : def.unit,
                 subtitle: subtitle(def), badge: def.badge, help: def.provenance, stale: stale(def.address),
                 emphasis: s.emphasis, progress: s.register == "battery_pct" ? reg?.value.doubleValue.map { $0 / 100 } : nil)
        }
    }

    private func subtitle(_ def: RegisterDefinition) -> String {
        [def.addressText, def.badge.label, def.confidence.map { "conf \($0)" }].compactMap { $0 }.joined(separator: " · ")
    }

    private func text(_ reg: DecodedRegister?, _ kind: TileSpec.Kind) -> String {
        guard let reg, let d = reg.value.doubleValue else { return reg?.value.display ?? "–" }
        switch kind {
        case let .number(p): return Fmt.number(d, precision: p)
        case .time: return Fmt.duration(seconds: d)
        case .label: return reg.value.display
        }
    }

    @ViewBuilder
    private var assistTile: some View {
        if let def = session.definition.register(named: "assist_level") {
            let level = session.snapshot.assistLevel
            let levels = session.snapshot["assist_levels"]
            let levelCount: String? = levels.flatMap { r -> String? in
                if case let .label(_, s) = r.value { return s.split(separator: " ").first.map(String.init) }
                return nil
            }
            Tile(title: "Assist level", value: level.map(String.init) ?? "–", unit: levelCount.map { "of \($0)" },
                 subtitle: subtitle(def), badge: def.badge, help: def.provenance + (levels.map { "\n" + $0.definition.provenance } ?? ""),
                 stale: stale(def.address), emphasis: true)
        }
    }

    @ViewBuilder
    private var derivedPowerTile: some View {
        if session.definition.register(named: "battery_voltage_v") != nil, session.definition.register(named: "battery_current_a") != nil {
            let v = session.snapshot.number("battery_voltage_v"), a = session.snapshot.number("battery_current_a")
            Tile(title: "Power (derived)", value: (v != nil && a != nil) ? String(format: "%.0f", v! * a!) : "–", unit: "W",
                 subtitle: "V × A, not a register", badge: .unrated,
                 help: "Computed here as battery_voltage_v × battery_current_a. There is no power register in the protocol file.")
        }
    }

    @ViewBuilder
    private func flagTile(title: String, bit: String) -> some View {
        if let def = session.definition.registers.first(where: { $0.bits.contains { $0.name == bit } }) {
            let on = session.snapshot.registers[def.address]?.value.flag(bit)
            Tile(title: title, value: on.map { $0 ? "ON" : "off" } ?? "–", subtitle: "\(def.addressText) bit \(def.bits.first { $0.name == bit }!.bit)",
                 badge: def.badge, help: def.provenance, stale: stale(def.address))
                .foregroundStyle(on == true ? Color.primary : Color.secondary)
        }
    }
}

private extension TileSpec.Kind {
    var isTime: Bool { if case .time = self { true } else { false } }
}

// MARK: - Chart

struct SeriesChart: View {
    let session: FiidoSession
    let name: String
    let title: String
    let window: ChartWindow
    let now: Date
    let markers: [Marker]
    let color: Color

    private var samples: [TelemetryHistory.Sample] {
        let all = session.history[name]
        guard let w = window.seconds else { return all }
        let cutoff = now.addingTimeInterval(-w)
        return all.filter { $0.date >= cutoff }
    }

    var body: some View {
        let s = samples
        let def = session.definition.register(named: name)
        VStack(alignment: .leading, spacing: 6) {
            HStack {
                Text(title).font(.subheadline.weight(.semibold))
                if let def { StatusBadge(kind: def.badge) }
                Spacer()
                if let last = s.last { Text(JSONValue.formatDouble(last.value) + " " + (def?.unit ?? "")).font(.caption.monospacedDigit()).foregroundStyle(.secondary) }
            }
            if s.count < 2 {
                Text("No data in this window").font(.caption).foregroundStyle(.secondary).frame(maxWidth: .infinity, minHeight: 130)
            } else {
                let from = s.first!.date
                Chart {
                    ForEach(Array(s.enumerated()), id: \.offset) { _, p in
                        LineMark(x: .value("Time", p.date), y: .value(def?.unit ?? "value", p.value))
                            .foregroundStyle(color)
                            .interpolationMethod(.stepEnd)
                    }
                    ForEach(markers.filter { $0.date >= from }) { m in
                        RuleMark(x: .value("Marker", m.date))
                            .foregroundStyle(.yellow.opacity(0.9))
                            .lineStyle(StrokeStyle(lineWidth: 1, dash: [3, 3]))
                            .annotation(position: .top, alignment: .leading, spacing: 0) {
                                Text(m.label).font(.system(size: 9)).padding(.horizontal, 3)
                                    .background(.yellow.opacity(0.25), in: RoundedRectangle(cornerRadius: 3))
                            }
                    }
                }
                .chartXAxis { AxisMarks(values: .automatic(desiredCount: 5)) }
                .frame(height: 140)
            }
        }
        .padding(10)
        .background(.background.secondary, in: RoundedRectangle(cornerRadius: 10))
        .overlay(RoundedRectangle(cornerRadius: 10).strokeBorder(.quaternary))
    }
}
