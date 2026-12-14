import SwiftUI

struct RootTabView: View {
    @EnvironmentObject var coordinator: BridgeCoordinator
    @State private var selectedTab: Int = 0

    var body: some View {
        ZStack(alignment: .top) {
            TabView(selection: $selectedTab) {
                MessagesTabView()
                    .tabItem {
                        Label("پیامک‌ها", systemImage: "message.fill")
                    }
                    .tag(0)

                CallsTabView()
                    .tabItem {
                        Label("تماس‌ها", systemImage: "phone.fill")
                    }
                    .tag(1)

                ContactsTabView(selectedTab: $selectedTab)
                    .tabItem {
                        Label("مخاطبین", systemImage: "person.2.fill")
                    }
                    .tag(2)

                ConnectionTabView()
                    .tabItem {
                        Label("اتصال", systemImage: coordinator.isAnyTransportConnected ? "antenna.radiowaves.left.and.right" : "exclamationmark.triangle.fill")
                    }
                    .tag(3)
            }

            if let err = coordinator.lastError, !err.isEmpty {
                HStack {
                    Image(systemName: "exclamationmark.triangle.fill")
                    Text(err)
                        .font(.caption.bold())
                        .lineLimit(2)
                    Spacer()
                    Button("بستن") {
                        coordinator.lastError = nil
                    }
                    .font(.caption.bold())
                }
                .padding(.horizontal, 14)
                .padding(.vertical, 10)
                .background(Color.red.opacity(0.92))
                .foregroundColor(.white)
            } else if coordinator.activeCall.state != "idle" && coordinator.activeCall.state != "ended" && !coordinator.showCallSheet {
                Button {
                    coordinator.showCallSheet = true
                } label: {
                    HStack {
                        Image(systemName: "phone.wave.2.fill")
                        Text("تماس فعال: \(coordinator.activeCall.displayTitle) — باز کردن")
                            .font(.subheadline.bold())
                        Spacer()
                    }
                    .padding(.horizontal, 16)
                    .padding(.vertical, 10)
                    .background(Color.green)
                    .foregroundColor(.white)
                }
            }
        }
        .fullScreenCover(isPresented: $coordinator.showCallSheet) {
            ActiveCallOverlayView()
                .environmentObject(coordinator)
                .environment(\.layoutDirection, .rightToLeft)
        }
        .onAppear {
            coordinator.startIfNeeded()
        }
    }
}

struct ActiveCallOverlayView: View {
    @EnvironmentObject var coordinator: BridgeCoordinator
    @State private var showDtmfPad: Bool = false

    private let dtmfKeys = [
        ["1", "2", "3"],
        ["4", "5", "6"],
        ["7", "8", "9"],
        ["*", "0", "#"]
    ]

    var body: some View {
        let call = coordinator.activeCall
        ZStack {
            LinearGradient(
                colors: [Color(red: 0.06, green: 0.10, blue: 0.20), Color.black],
                startPoint: .top,
                endPoint: .bottom
            )
            .ignoresSafeArea()

            VStack(spacing: 22) {
                HStack {
                    Button("کوچک کردن") {
                        coordinator.showCallSheet = false
                    }
                    .foregroundColor(.cyan)
                    Spacer()
                }
                .padding(.horizontal, 24)
                .padding(.top, 12)

                VStack(spacing: 8) {
                    Text(stateDescription(call))
                        .font(.headline)
                        .foregroundColor(.cyan)

                    Text(call.displayTitle)
                        .font(.system(size: 30, weight: .bold))
                        .foregroundColor(.white)
                        .multilineTextAlignment(.center)

                    if !call.number.isEmpty && call.contactName != nil {
                        Text(call.number)
                            .font(.title3)
                            .foregroundColor(.gray)
                            .environment(\.layoutDirection, .leftToRight)
                    }

                    if call.audioStream {
                        Text("صدا: دریافت \(coordinator.audioRxPackets) • ارسال \(coordinator.audioTxPackets)")
                            .font(.caption.monospacedDigit())
                            .padding(.horizontal, 10)
                            .padding(.vertical, 4)
                            .background(Color.green.opacity(0.22))
                            .foregroundColor(.green)
                            .clipShape(Capsule())

                        Text(coordinator.audioDiagnostic)
                            .font(.caption2)
                            .foregroundColor(.gray)
                    }
                }

                Spacer()

                if showDtmfPad {
                    VStack(spacing: 10) {
                        ForEach(dtmfKeys, id: \.self) { row in
                            HStack(spacing: 18) {
                                ForEach(row, id: \.self) { digit in
                                    Button {
                                        coordinator.sendDtmf(digit)
                                    } label: {
                                        Text(digit)
                                            .font(.title2.bold())
                                            .frame(width: 60, height: 60)
                                            .background(Color.white.opacity(0.16))
                                            .foregroundColor(.white)
                                            .clipShape(Circle())
                                    }
                                }
                            }
                        }
                    }
                    .environment(\.layoutDirection, .leftToRight)
                } else {
                    // Full-Duplex Audio & Call Controls (Works over Wi-Fi AND Bluetooth BLE L2CAP!)
                    VStack(spacing: 16) {
                        HStack(spacing: 22) {
                            CallActionCircleButton(
                                icon: coordinator.iphoneSpeakerOn ? "speaker.wave.3.fill" : "ear",
                                label: "اسپیکر آیفون",
                                active: coordinator.iphoneSpeakerOn
                            ) {
                                coordinator.toggleIphoneSpeaker()
                            }

                            CallActionCircleButton(
                                icon: call.muted ? "mic.slash.fill" : "mic.fill",
                                label: "بی‌صدا",
                                active: call.muted
                            ) {
                                coordinator.setCallMute(!call.muted)
                            }

                            CallActionCircleButton(
                                icon: "waveform.circle.fill",
                                label: "صدای دوطرفه",
                                active: call.audioStream
                            ) {
                                coordinator.toggleAmbientAudioStream()
                            }
                        }

                        HStack(spacing: 22) {
                            CallActionCircleButton(
                                icon: "circle.grid.3x3.fill",
                                label: "کیپد DTMF",
                                active: showDtmfPad
                            ) {
                                showDtmfPad.toggle()
                            }

                            CallActionCircleButton(
                                icon: "pause.circle.fill",
                                label: "انتظار",
                                active: call.hold
                            ) {
                                coordinator.setCallHold(!call.hold)
                            }

                            CallActionCircleButton(
                                icon: call.speaker ? "iphone.radiowaves.left.and.right" : "iphone",
                                label: "اسپیکر اندروید",
                                active: call.speaker
                            ) {
                                coordinator.toggleSpeaker()
                            }
                        }
                    }
                }

                if showDtmfPad {
                    Button("بستن کیپد") {
                        showDtmfPad = false
                    }
                    .foregroundColor(.cyan)
                }

                Spacer()

                HStack(spacing: 48) {
                    if call.state == "ringing" {
                        Button {
                            coordinator.answerCall()
                        } label: {
                            VStack(spacing: 8) {
                                Image(systemName: "phone.fill")
                                    .font(.title)
                                    .frame(width: 72, height: 72)
                                    .background(Color.green)
                                    .foregroundColor(.white)
                                    .clipShape(Circle())
                                Text("پاسخ")
                                    .foregroundColor(.white)
                                    .font(.subheadline)
                            }
                        }
                    }

                    Button {
                        coordinator.hangupCall()
                    } label: {
                        VStack(spacing: 8) {
                            Image(systemName: "phone.down.fill")
                                .font(.title)
                                .frame(width: 72, height: 72)
                                .background(Color.red)
                                .foregroundColor(.white)
                                .clipShape(Circle())
                            Text(call.state == "ringing" ? "رد تماس" : "قطع تماس")
                                .foregroundColor(.white)
                                .font(.subheadline)
                        }
                    }
                }
                .padding(.bottom, 36)
            }
        }
    }

    private func stateDescription(_ call: ActiveCallModel) -> String {
        if call.hold { return "تماس در حالت انتظار (Hold)" }
        switch call.state {
        case "ringing": return "تماس ورودی از سیم‌کارت اندروید..."
        case "dialing": return "در حال شماره‌گیری..."
        case "active": return call.audioStream ? "در حال مکالمه دوطرفه روی آیفون" : "در حال مکالمه"
        default: return "تماس پایان یافت"
        }
    }
}

private struct CallActionCircleButton: View {
    let icon: String
    let label: String
    let active: Bool
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            VStack(spacing: 6) {
                Image(systemName: icon)
                    .font(.title3)
                    .frame(width: 56, height: 56)
                    .background(active ? Color.white : Color.white.opacity(0.15))
                    .foregroundColor(active ? .black : .white)
                    .clipShape(Circle())
                Text(label)
                    .font(.caption)
                    .foregroundColor(.white.opacity(0.85))
            }
        }
    }
}
