import Foundation
import FiidoKit
import SwiftUI

struct GATTView: View {
    @Environment(FiidoSession.self) private var session

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                PaneHeader(title: "GATT explorer", subtitle: "Services and characteristics of the connected device.")
                Spacer()
                Button { Task { await session.exploreGATT() } } label: { Label("Read values", systemImage: "arrow.down.circle") }
                    .disabled(!session.connectionState.isConnected)
                    .help("Reads readable characteristics outside closed services. Nothing is written or subscribed.")
            }
            if session.gattServices.isEmpty {
                ContentUnavailableView("No GATT data", systemImage: "point.3.connected.trianglepath.dotted",
                                       description: Text("Connect first. Services appear after discovery."))
            } else {
                List {
                    ForEach(session.gattServices) { svc in
                        Section {
                            ForEach(svc.characteristics) { c in CharacteristicRow(characteristic: c, serviceClosed: svc.isClosed) }
                        } header: {
                            HStack(spacing: 8) {
                                Image(systemName: svc.isClosed ? "lock.fill" : "square.stack.3d.up")
                                    .foregroundStyle(svc.isClosed ? Color.red : Color.secondary)
                                Text(BLEUUID.short(svc.uuid)).font(.system(.body, design: .monospaced).weight(.semibold))
                                if BLEUUID.short(svc.uuid) != svc.uuid { Text(svc.uuid).font(.system(size: 10, design: .monospaced)).foregroundStyle(.tertiary) }
                                if svc.isClosed { StatusBadge(kind: .closed, text: "closed, not accessed") }
                                if svc.uuid == session.definition.primaryChannel?.service { StatusBadge(kind: .verified, text: "Fd channel") }
                            }
                        }
                    }
                }
            }
        }
        .padding(20)
    }
}

private struct CharacteristicRow: View {
    @Environment(FiidoSession.self) private var session
    let characteristic: GATTCharacteristic
    let serviceClosed: Bool

    private var closed: Bool { characteristic.isClosed || serviceClosed }

    var body: some View {
        HStack(alignment: .top, spacing: 10) {
            Image(systemName: closed ? "lock.fill" : "circle.fill")
                .font(.system(size: closed ? 11 : 5))
                .foregroundStyle(closed ? Color.red : Color.secondary)
                .frame(width: 16)
            VStack(alignment: .leading, spacing: 3) {
                HStack(spacing: 6) {
                    Text(BLEUUID.short(characteristic.uuid)).font(.system(.callout, design: .monospaced))
                    ForEach(characteristic.properties.names, id: \.self) { Chip(text: $0) }
                    if closed { StatusBadge(kind: .closed, text: "closed, not accessed") }
                    if characteristic.uuid == session.definition.primaryChannel?.notify { StatusBadge(kind: .documented, text: "Fd notify") }
                    if characteristic.uuid == session.definition.primaryChannel?.write { StatusBadge(kind: .documented, text: "Fd write") }
                }
                if closed {
                    Text("Deny-listed (update/OTA area). Never read, written or subscribed.").font(.caption).foregroundStyle(.secondary)
                } else if let v = characteristic.value {
                    HStack(spacing: 8) {
                        MonoText(Hex.string(v))
                        if let t = characteristic.textValue { Text("“\(t)”").foregroundStyle(.secondary) }
                    }
                } else if let e = characteristic.readError {
                    Text(e).font(.caption).foregroundStyle(.orange)
                }
            }
        }
        .opacity(closed ? 0.6 : 1)
    }
}
