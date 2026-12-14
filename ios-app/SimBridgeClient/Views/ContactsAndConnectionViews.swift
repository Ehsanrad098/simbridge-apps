import SwiftUI

struct ContactsTabView: View {
    @EnvironmentObject var coordinator: BridgeCoordinator
    @Binding var selectedTab: Int
    @State private var searchText: String = ""

    private var filteredContacts: [ContactModel] {
        let q = searchText.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !q.isEmpty else { return coordinator.contacts }
        return coordinator.contacts.filter {
            $0.name.lowercased().contains(q) || $0.number.contains(q)
        }
    }

    var body: some View {
        NavigationStack {
            List(filteredContacts) { contact in
                HStack {
                    VStack(alignment: .leading, spacing: 4) {
                        Text(contact.name)
                            .font(.headline)
                        Text(contact.number)
                            .font(.caption)
                            .foregroundColor(.secondary)
                            .environment(\.layoutDirection, .leftToRight)
                    }
                    Spacer()
                    NavigationLink {
                        ThreadChatView(threadId: "", address: contact.number, displayTitle: contact.name)
                    } label: {
                        Image(systemName: "message.fill")
                            .foregroundColor(.cyan)
                            .padding(8)
                    }
                    .buttonStyle(.borderless)

                    Button {
                        coordinator.dial(number: contact.number)
                    } label: {
                        Image(systemName: "phone.fill")
                            .foregroundColor(.green)
                            .padding(8)
                    }
                    .buttonStyle(.borderless)
                }
            }
            .searchable(text: $searchText, prompt: "جستجوی نام یا شماره...")
            .refreshable {
                coordinator.requestFullSync()
            }
            .navigationTitle("مخاطبین اندروید")
        }
    }
}

struct ConnectionTabView: View {
    @EnvironmentObject var coordinator: BridgeCoordinator
    @State private var pairingLinkInput: String = ""
    @State private var portString: String = "8765"

    var body: some View {
        NavigationStack {
            Form {
                Section("وضعیت زنده ارتباط") {
                    HStack {
                        Label("وای‌فای / هات‌اسپات", systemImage: "wifi")
                        Spacer()
                        Text(coordinator.wifiStatusText)
                            .font(.subheadline.bold())
                            .foregroundColor(coordinator.wifiConnected ? .green : .orange)
                    }

                    HStack {
                        Label("بلوتوث کم‌مصرف (BLE)", systemImage: "dot.radiowaves.left.and.right")
                        Spacer()
                        Text(coordinator.bleStatusText)
                            .font(.subheadline.bold())
                            .foregroundColor(coordinator.bleConnected ? .green : .orange)
                    }

                    if coordinator.isAnyTransportConnected {
                        HStack {
                            Label(coordinator.androidDeviceName, systemImage: "iphone.gen2")
                            Spacer()
                            Text("باتری \(coordinator.androidBattery)%")
                                .font(.caption.bold())
                                .foregroundColor(.secondary)
                        }

                        Button {
                            coordinator.toggleAudioTest()
                        } label: {
                            HStack {
                                Label(
                                    coordinator.isAudioTestActive ? "توقف تست صدا" : "تست دوطرفه صدا (بدون تماس)",
                                    systemImage: coordinator.isAudioTestActive ? "stop.circle.fill" : "waveform.and.mic"
                                )
                                Spacer()
                                if coordinator.isAudioTestActive {
                                    Text("RX:\(coordinator.audioRxPackets) TX:\(coordinator.audioTxPackets)")
                                        .font(.caption.monospacedDigit())
                                }
                            }
                        }
                        .foregroundColor(coordinator.isAudioTestActive ? .red : .cyan)

                        if coordinator.isAudioTestActive || coordinator.audioDiagnostic != "آماده" {
                            Text("وضعیت صدا: \(coordinator.audioDiagnostic)")
                                .font(.caption2)
                                .foregroundColor(.secondary)
                        }
                    }

                    if let err = coordinator.lastError {
                        Text(err)
                            .font(.footnote)
                            .foregroundColor(.red)
                    }
                }

                if !coordinator.discoveredHosts.isEmpty {
                    Section("گوشی‌های اندروید پیداشده در شبکه (خودکار)") {
                        ForEach(coordinator.discoveredHosts) { item in
                            Button {
                                coordinator.hostIp = item.host
                                coordinator.hostPort = item.port
                                portString = String(item.port)
                                coordinator.connectAll()
                            } label: {
                                HStack {
                                    VStack(alignment: .leading) {
                                        Text(item.name)
                                            .font(.headline)
                                        Text("\(item.host):\(item.port)")
                                            .font(.caption)
                                            .foregroundColor(.secondary)
                                    }
                                    Spacer()
                                    Text("اتصال")
                                        .font(.subheadline.bold())
                                        .foregroundColor(.cyan)
                                }
                            }
                        }
                    }
                }

                Section("تنظیمات اتصال (IP هات‌اسپات/وای‌فای و رمز PIN)") {
                    HStack {
                        Text("آدرس IP اندروید")
                        Spacer()
                        TextField("192.168.43.1", text: $coordinator.hostIp)
                            .keyboardType(.URL)
                            .multilineTextAlignment(.leading)
                            .environment(\.layoutDirection, .leftToRight)
                    }

                    HStack {
                        Text("پورت")
                        Spacer()
                        TextField("8765", text: $portString)
                            .keyboardType(.numberPad)
                            .multilineTextAlignment(.leading)
                            .environment(\.layoutDirection, .leftToRight)
                            .onChange(of: portString) { newVal in
                                if let p = Int(DigitNormalizer.normalize(newVal)), p > 0 {
                                    coordinator.hostPort = p
                                }
                            }
                    }

                    HStack {
                        Text("رمز پین (PIN)")
                        Spacer()
                        SecureField("1234", text: $coordinator.pin)
                            .keyboardType(.numberPad)
                            .multilineTextAlignment(.leading)
                            .environment(\.layoutDirection, .leftToRight)
                    }

                    Button {
                        coordinator.connectAll()
                    } label: {
                        HStack {
                            Spacer()
                            Label("ذخیره و اتصال مجدد (وای‌فای + بلوتوث)", systemImage: "bolt.horizontal.circle.fill")
                                .font(.headline)
                            Spacer()
                        }
                    }
                    .tint(.cyan)
                }

                Section("اتصال سریع با لینک QR") {
                    TextField("simbridge://192.168.43.1:8765?pin=1234", text: $pairingLinkInput)
                        .environment(\.layoutDirection, .leftToRight)
                    Button("اعمال لینک جفت‌سازی") {
                        _ = coordinator.applyPairingUri(pairingLinkInput)
                    }
                    .disabled(pairingLinkInput.isEmpty)
                }
            }
            .navigationTitle("اتصال دوگانه")
            .onAppear {
                portString = String(coordinator.hostPort)
            }
        }
    }
}
