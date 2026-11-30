import SwiftUI

struct CallsTabView: View {
    @EnvironmentObject var coordinator: BridgeCoordinator
    @State private var dialNumber: String = ""
    @State private var mode: Int = 0 // 0 = Keypad, 1 = History

    private let keys = [
        ["1", "2", "3"],
        ["4", "5", "6"],
        ["7", "8", "9"],
        ["*", "0", "#"]
    ]

    var body: some View {
        NavigationStack {
            VStack(spacing: 12) {
                Picker("حالت نمایش", selection: $mode) {
                    Text("شماره‌گیر").tag(0)
                    Text("تاریخچه تماس").tag(1)
                }
                .pickerStyle(.segmented)
                .padding(.horizontal, 16)

                if mode == 0 {
                    VStack(spacing: 16) {
                        Spacer()

                        Text(dialNumber.isEmpty ? " " : dialNumber)
                            .font(.system(size: 32, weight: .semibold, design: .rounded))
                            .lineLimit(1)
                            .minimumScaleFactor(0.6)
                            .environment(\.layoutDirection, .leftToRight)
                            .padding(.horizontal, 20)

                        VStack(spacing: 14) {
                            ForEach(keys, id: \.self) { row in
                                HStack(spacing: 22) {
                                    ForEach(row, id: \.self) { key in
                                        Button {
                                            dialNumber.append(key)
                                        } label: {
                                            Text(key)
                                                .font(.system(size: 28, weight: .medium))
                                                .frame(width: 74, height: 74)
                                                .background(Color(white: 0.16))
                                                .foregroundColor(.white)
                                                .clipShape(Circle())
                                        }
                                    }
                                }
                            }
                        }
                        .environment(\.layoutDirection, .leftToRight)

                        HStack(spacing: 36) {
                            Color.clear.frame(width: 44, height: 44)

                            Button {
                                coordinator.dial(number: dialNumber)
                            } label: {
                                Image(systemName: "phone.fill")
                                    .font(.title)
                                    .frame(width: 74, height: 74)
                                    .background(Color.green)
                                    .foregroundColor(.white)
                                    .clipShape(Circle())
                            }
                            .disabled(dialNumber.isEmpty)

                            Button {
                                if !dialNumber.isEmpty {
                                    dialNumber.removeLast()
                                }
                            } label: {
                                Image(systemName: "delete.left.fill")
                                    .font(.title2)
                                    .foregroundColor(dialNumber.isEmpty ? .clear : .gray)
                                    .frame(width: 44, height: 44)
                            }
                            .disabled(dialNumber.isEmpty)
                        }
                        .environment(\.layoutDirection, .leftToRight)

                        Spacer()
                    }
                } else {
                    List(coordinator.callLogs) { log in
                        Button {
                            dialNumber = log.number
                            mode = 0
                        } label: {
                            HStack {
                                Image(systemName: iconForCallType(log.callType))
                                    .foregroundColor(log.callType == "missed" ? .red : .cyan)
                                VStack(alignment: .leading, spacing: 4) {
                                    Text(log.displayTitle)
                                        .font(.headline)
                                        .foregroundColor(log.callType == "missed" ? .red : .primary)
                                    Text(log.number)
                                        .font(.caption)
                                        .foregroundColor(.secondary)
                                        .environment(\.layoutDirection, .leftToRight)
                                }
                                Spacer()
                                Text(labelForCallType(log.callType))
                                    .font(.caption2)
                                    .foregroundColor(.secondary)
                            }
                        }
                    }
                    .refreshable {
                        coordinator.requestFullSync()
                    }
                }
            }
            .navigationTitle("تماس‌ها")
            .toolbar {
                ToolbarItem(placement: .navigationBarTrailing) {
                    SimSlotPicker()
                }
            }
        }
    }

    private func iconForCallType(_ type: String) -> String {
        switch type {
        case "incoming": return "phone.arrow.down.left"
        case "outgoing": return "phone.arrow.up.right"
        case "missed": return "phone.badge.exclamationmark"
        default: return "phone"
        }
    }

    private func labelForCallType(_ type: String) -> String {
        switch type {
        case "incoming": return "ورودی"
        case "outgoing": return "خروجی"
        case "missed": return "بی‌پاسخ"
        case "rejected": return "رد شده"
        default: return ""
        }
    }
}
