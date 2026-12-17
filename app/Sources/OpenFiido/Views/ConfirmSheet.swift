import Foundation
import FiidoKit
import SwiftUI

/// The confirmation every write goes through: exact frame, before and planned values, bit diff,
/// status and restriction warnings. Cancel is the default answer.
struct ConfirmSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(FiidoSession.self) private var session
    let pending: ConfirmCoordinator.Pending
    @State private var understood = false

    private var plan: WritePlan { pending.plan }
    private var register: RegisterDefinition? { session.definition.register(at: plan.address) }

    var body: some View {
        VStack(spacing: 0) {
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    header
                    if plan.isRestricted { restrictionWarning }
                    frameSection
                    valueSection
                    if let reg = register, !reg.bits.isEmpty, let before = plan.before?.first, let after = plan.payload.first {
                        bitDiff(reg, before: before, after: after)
                    }
                    if !plan.notes.isEmpty { notes }
                }
                .padding(20)
            }
            Divider()
            footer
        }
        .frame(width: 600, height: plan.isRestricted ? 640 : 560)
    }

    private var header: some View {
        HStack(alignment: .top) {
            VStack(alignment: .leading, spacing: 4) {
                Text("Confirm write").font(.title3.weight(.semibold))
                Text(plan.summary).font(.callout)
            }
            Spacer()
            VStack(alignment: .trailing, spacing: 4) {
                StatusBadge(kind: BadgeKind(status: plan.status))
                if plan.isRestricted { StatusBadge(kind: .restricted) }
            }
        }
    }

    private var restrictionWarning: some View {
        Callout(symbol: "exclamationmark.triangle.fill",
                text: "RESTRICTED (\(plan.restrictedReason ?? "legal")): this write can change the bike's speed limit, throttle or assist behaviour so it may no longer comply with road rules. Use only on private land. You are responsible for the result.",
                tint: .red)
    }

    private var frameSection: some View {
        GroupBox("Frame to be written") {
            VStack(alignment: .leading, spacing: 6) {
                HexText(hex: plan.frameHex, font: .system(size: 14, design: .monospaced))
                Text("type \(Hex.byte(plan.frameType)) · addr \(Hex.address(plan.address)) · payload \(Hex.string(plan.payload)) · last byte is the XOR checksum")
                    .font(.caption).foregroundStyle(.secondary)
                if let cmd = plan.command {
                    Text("command \(cmd)" + (plan.isReadModifyWrite ? " · read-modify-write" : "")).font(.caption).foregroundStyle(.secondary)
                } else {
                    Text("raw register write").font(.caption).foregroundStyle(.secondary)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(4)
        }
    }

    private var valueSection: some View {
        GroupBox("Register \(plan.register ?? "") \(Hex.address(plan.address))") {
            Grid(alignment: .leading, horizontalSpacing: 14, verticalSpacing: 6) {
                GridRow {
                    Text("Before").foregroundStyle(.secondary)
                    MonoText(Fmt.bytes(plan.before), size: 13)
                    Text(decoded(plan.before)).foregroundStyle(.secondary)
                }
                GridRow {
                    Text("Planned").foregroundStyle(.secondary)
                    MonoText(Hex.string(plan.payload), size: 13).fontWeight(.semibold)
                    Text(decoded(plan.payload)).foregroundStyle(.secondary)
                }
            }
            .font(.callout)
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(4)
        }
    }

    private func decoded(_ bytes: [UInt8]?) -> String {
        guard let bytes, let reg = register, bytes.count >= reg.size, let v = reg.decode(Array(bytes.prefix(reg.size))) else { return "" }
        return v.display + (reg.unit.map { " " + $0 } ?? "")
    }

    private func bitDiff(_ reg: RegisterDefinition, before: UInt8, after: UInt8) -> some View {
        GroupBox("Bit diff (\(reg.name))") {
            Grid(horizontalSpacing: 8, verticalSpacing: 4) {
                GridRow {
                    Text("bit").gridColumnAlignment(.leading)
                    ForEach((0 ..< 8).reversed(), id: \.self) { b in Text("\(b)").frame(width: 56) }
                }
                GridRow {
                    Text("name")
                    ForEach((0 ..< 8).reversed(), id: \.self) { b in
                        Text(reg.bits.first { $0.bit == b }?.name ?? "·").lineLimit(1).minimumScaleFactor(0.6).frame(width: 56)
                    }
                }
                GridRow {
                    Text("before")
                    ForEach((0 ..< 8).reversed(), id: \.self) { b in Text("\((before >> UInt8(b)) & 1)").frame(width: 56) }
                }
                GridRow {
                    Text("after")
                    ForEach((0 ..< 8).reversed(), id: \.self) { b in
                        let a = (after >> UInt8(b)) & 1, o = (before >> UInt8(b)) & 1
                        let closed = reg.closedBits.contains(b)
                        Text("\(a)")
                            .fontWeight(a != o ? .bold : .regular)
                            .frame(width: 56)
                            .background((closed ? Color.red : Color.orange).opacity(a != o ? 0.3 : 0), in: RoundedRectangle(cornerRadius: 4))
                    }
                }
            }
            .font(.system(size: 11, design: .monospaced))
            .padding(4)
            let changed = (0 ..< 8).filter { (before ^ after) >> UInt8($0) & 1 == 1 }
            Text(changed.isEmpty ? "No bit changes." : "Changes bit" + (changed.count > 1 ? "s " : " ") + changed.reversed().map { b in
                "\(b)" + (reg.bits.first { $0.bit == b }.map { " (\($0.name))" } ?? "")
            }.joined(separator: ", "))
                .font(.caption).foregroundStyle(.secondary).padding(.horizontal, 4)
        }
    }

    private var notes: some View {
        VStack(alignment: .leading, spacing: 6) {
            ForEach(plan.notes, id: \.self) { n in
                Label(n, systemImage: "info.circle").font(.callout).foregroundStyle(.secondary)
            }
        }
    }

    private var footer: some View {
        HStack {
            if plan.isRestricted {
                Toggle("I understand this is not road-legal", isOn: $understood)
            } else {
                Text("The register is read back after a short pause to check the result.").font(.caption).foregroundStyle(.secondary)
            }
            Spacer()
            Button("Cancel", role: .cancel) { model.confirm.resolve(id: pending.id, false) }
                .keyboardShortcut(.cancelAction)
            Button(plan.isRestricted ? "Send restricted write" : "Send") { model.confirm.resolve(id: pending.id, true) }
                .keyboardShortcut(.defaultAction)
                .tint(plan.isRestricted ? .red : .accentColor)
                .buttonStyle(.borderedProminent)
                .disabled(plan.isRestricted && !understood)
        }
        .padding(14)
    }
}
