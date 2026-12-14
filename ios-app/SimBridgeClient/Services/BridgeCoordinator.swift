import Foundation
import SwiftUI

@MainActor
final class BridgeCoordinator: ObservableObject {
    // Connection state
    @Published var wifiConnected: Bool = false
    @Published var wifiStatusText: String = "قطع"
    @Published var bleConnected: Bool = false
    @Published var bleStatusText: String = "در انتظار اسکن"
    @Published var discoveredHosts: [DiscoveredHost] = []

    // Saved settings
    @Published var hostIp: String = UserDefaults.standard.string(forKey: "sb_host_ip") ?? "192.168.43.1"
    @Published var hostPort: Int = {
        let p = UserDefaults.standard.integer(forKey: "sb_host_port")
        return p > 0 ? p : BridgeUUIDs.defaultPort
    }()
    @Published var pin: String = UserDefaults.standard.string(forKey: "sb_pin") ?? "1234"
    @Published var selectedSimSlot: Int = 0

    // Remote Android device state
    @Published var androidDeviceName: String = "گوشی اندروید"
    @Published var androidBattery: Int = 100
    @Published var sims: [SimCardModel] = [SimCardModel(slot: 0, subId: -1, carrier: "سیم‌کارت ۱")]
    @Published var activeCall: ActiveCallModel = .idle
    @Published var showCallSheet: Bool = false
    @Published var iphoneSpeakerOn: Bool = false
    @Published var audioRxPackets: Int = 0
    @Published var audioTxPackets: Int = 0
    @Published var audioDiagnostic: String = "آماده"
    @Published var isAudioTestActive: Bool = false

    // Synced data
    @Published var smsThreads: [SmsThreadModel] = []
    @Published var currentThreadMessages: [SmsMessageModel] = []
    @Published var callLogs: [CallLogModel] = []
    @Published var contacts: [ContactModel] = []
    @Published var lastError: String?

    private let wifiService = WifiSocketService()
    private let bleService = BleCentralService()
    private let callKit = CallKitManager()
    private let voiceEngine = VoiceDuplexEngine()
    private var recentSmsKeys: Set<String> = []
    private var hasStarted: Bool = false
    private var lastSyncRequestAt: Date = .distantPast
    private var lastShownCallId: String = ""
    private var recentlyEndedCallId: String = ""
    private var recentlyEndedAt: Date = .distantPast

    var isAnyTransportConnected: Bool {
        wifiConnected || bleConnected
    }

    init() {
        wireCallbacks()
    }

    func startIfNeeded() {
        guard !hasStarted else { return }
        hasStarted = true
        NotificationHelper.shared.configure()
        wifiService.startBonjourDiscovery()
        bleService.startScanning(pin: pin)
        if let gw = WifiSocketService.detectWifiGatewayCandidate() {
            wifiService.probeCandidateHost(gw, port: hostPort) { [weak self] reachableIp, reachablePort in
                guard let self = self, !self.wifiConnected else { return }
                self.hostIp = reachableIp
                self.hostPort = reachablePort
                self.saveSettings()
                self.wifiService.connect(host: reachableIp, port: reachablePort, pin: self.pin)
            }
        }
        if !hostIp.isEmpty {
            wifiService.connect(host: hostIp, port: hostPort, pin: pin)
        }
    }

    private func wireCallbacks() {
        wifiService.onConnectionChanged = { [weak self] connected, status in
            Task { @MainActor in
                self?.wifiConnected = connected
                self?.wifiStatusText = status
            }
        }

        wifiService.onHostsDiscovered = { [weak self] hosts in
            Task { @MainActor in
                guard let self = self else { return }
                self.discoveredHosts = hosts
                // Auto-connect if not yet connected on Wi-Fi
                if !self.wifiConnected, let first = hosts.first {
                    self.hostIp = first.host
                    self.hostPort = first.port
                    self.saveSettings()
                    self.wifiService.connect(host: first.host, port: first.port, pin: self.pin)
                }
            }
        }

        wifiService.onJsonReceived = { [weak self] dict in
            Task { @MainActor in
                self?.handleIncomingJson(dict, fromBle: false)
            }
        }

        bleService.onStateChanged = { [weak self] connected, status in
            Task { @MainActor in
                self?.bleConnected = connected
                self?.bleStatusText = status
            }
        }

        bleService.onHostInfoDiscovered = { [weak self] ip, port in
            Task { @MainActor in
                guard let self = self else { return }
                if !self.wifiConnected {
                    self.wifiService.probeCandidateHost(ip, port: port) { [weak self] reachableIp, reachablePort in
                        guard let self = self, !self.wifiConnected else { return }
                        self.hostIp = reachableIp
                        self.hostPort = reachablePort
                        self.saveSettings()
                        self.wifiService.connect(host: reachableIp, port: reachablePort, pin: self.pin)
                    }
                }
            }
        }

        bleService.onJsonReceived = { [weak self] dict in
            Task { @MainActor in
                guard let self = self else { return }
                self.handleIncomingJson(dict, fromBle: true)
                // If BLE woke us up in background while Wi-Fi socket dropped, opportunistically reconnect Wi-Fi
                if !self.wifiConnected, !self.hostIp.isEmpty {
                    self.wifiService.connect(host: self.hostIp, port: self.hostPort, pin: self.pin)
                }
            }
        }

        callKit.onAnswerCall = { [weak self] in
            Task { @MainActor in
                self?.answerCall()
            }
        }

        callKit.onEndCall = { [weak self] in
            Task { @MainActor in
                self?.hangupCall()
            }
        }

        callKit.onMuteChanged = { [weak self] muted in
            Task { @MainActor in
                self?.setCallMute(muted)
            }
        }

        callKit.onHoldChanged = { [weak self] held in
            Task { @MainActor in
                self?.setCallHold(held)
            }
        }

        callKit.onPlayDtmf = { [weak self] digits in
            Task { @MainActor in
                for ch in digits {
                    self?.sendDtmf(String(ch))
                }
            }
        }

        callKit.onAudioSessionActivated = { [weak self] in
            Task { @MainActor in
                guard let self = self else { return }
                if self.activeCall.state == "active" || self.activeCall.audioStream {
                    self.voiceEngine.start(useIphoneSpeaker: self.iphoneSpeakerOn, forceRestart: true)
                }
            }
        }

        callKit.onAudioSessionDeactivated = { [weak self] in
            Task { @MainActor in
                self?.voiceEngine.stop()
            }
        }

        voiceEngine.onStatsChanged = { [weak self] rx, tx in
            self?.audioRxPackets = rx
            self?.audioTxPackets = tx
        }

        voiceEngine.onDiagnosticChanged = { [weak self] diag in
            self?.audioDiagnostic = diag
        }

        // Inbound μ-law audio from Wi-Fi WebSocket or BLE L2CAP
        wifiService.onAudioMuLawReceived = { [weak self] data in
            self?.voiceEngine.playInboundMuLaw(data)
        }

        bleService.onAudioMuLawReceived = { [weak self] data in
            guard let self = self else { return }
            // Avoid double playback if Wi-Fi WebSocket is also delivering frames
            if !self.wifiService.isConnected {
                self.voiceEngine.playInboundMuLaw(data)
            }
        }

        // Outbound μ-law microphone audio from iPhone / AirPods -> Android
        voiceEngine.onOutboundMuLawFrame = { [weak self] frame in
            guard let self = self else { return }
            if self.bleService.isL2capAudioReady && !self.wifiService.isConnected {
                self.bleService.sendAudioMuLaw(frame)
            } else if self.wifiService.isConnected {
                self.wifiService.sendAudioMuLaw(frame)
            } else if self.bleService.isL2capAudioReady {
                self.bleService.sendAudioMuLaw(frame)
            }
        }

        NotificationHelper.shared.onQuickReplySms = { [weak self] address, body, simSlot in
            Task { @MainActor in
                self?.sendSms(to: address, body: body, simSlot: simSlot)
            }
        }
    }

    func saveSettings() {
        let cleanPin = DigitNormalizer.normalize(pin).filter(\.isNumber)
        if !cleanPin.isEmpty { pin = cleanPin }
        UserDefaults.standard.set(hostIp, forKey: "sb_host_ip")
        UserDefaults.standard.set(hostPort, forKey: "sb_host_port")
        UserDefaults.standard.set(pin, forKey: "sb_pin")
    }

    func connectAll() {
        saveSettings()
        wifiService.startBonjourDiscovery()
        wifiService.connect(host: hostIp, port: hostPort, pin: pin)
        bleService.startScanning(pin: pin)
    }

    func applyPairingUri(_ uriString: String) -> Bool {
        // Format: simbridge://192.168.43.1:8765?pin=1234
        guard let comps = URLComponents(string: uriString.trimmingCharacters(in: .whitespacesAndNewlines)),
              let host = comps.host, !host.isEmpty else {
            return false
        }
        hostIp = host
        if let p = comps.port, p > 0 { hostPort = p }
        if let qPin = comps.queryItems?.first(where: { $0.name == "pin" })?.value, !qPin.isEmpty {
            pin = qPin
        }
        connectAll()
        return true
    }

    // MARK: - Outbound Actions (Prefer Wi-Fi, Seamless Fallback to BLE)

    private func sendCommand(_ payload: [String: Any], preferWifi: Bool = true) {
        if preferWifi && wifiService.isConnected {
            wifiService.sendJson(payload) { [weak self] in
                if self?.bleService.isReady == true {
                    self?.bleService.sendJson(payload)
                }
            }
        } else if bleService.isReady {
            bleService.sendJson(payload)
        } else {
            wifiService.sendJson(payload)
        }
    }

    func requestFullSync(force: Bool = false) {
        let now = Date()
        if !force && now.timeIntervalSince(lastSyncRequestAt) < 2.0 {
            return
        }
        lastSyncRequestAt = now
        sendCommand(["type": "sync_request", "limit": 50, "includeContacts": true])
    }

    func loadThreadMessages(threadId: String, address: String) {
        currentThreadMessages = []
        sendCommand([
            "type": "thread_request",
            "threadId": threadId,
            "address": address
        ])
    }

    func sendSms(to address: String, body: String, simSlot: Int? = nil) {
        let cleanAddr = DigitNormalizer.normalize(address).trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanBody = body.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleanAddr.isEmpty, !cleanBody.isEmpty else { return }

        let chosenSim = simSlot ?? selectedSimSlot
        let tempId = UUID().uuidString

        // Optimistic UI append
        currentThreadMessages.append(
            SmsMessageModel(
                id: tempId,
                address: cleanAddr,
                body: cleanBody,
                timestamp: Date().timeIntervalSince1970 * 1000,
                outgoing: true,
                otp: nil
            )
        )

        sendCommand([
            "type": "sms_send",
            "tempId": tempId,
            "address": cleanAddr,
            "body": cleanBody,
            "simSlot": chosenSim
        ])
    }

    func dial(number: String, simSlot: Int? = nil) {
        let clean = DigitNormalizer.normalize(number).trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty else { return }
        // Optimistically present dialing overlay immediately for responsive UX
        let callId = UUID().uuidString
        activeCall = ActiveCallModel(
            callId: callId,
            state: "dialing",
            number: clean,
            contactName: nil,
            simSlot: simSlot ?? selectedSimSlot,
            speaker: false,
            muted: false,
            hold: false,
            audioStream: false
        )
        showCallSheet = true
        sendCommand([
            "type": "dial",
            "number": clean,
            "simSlot": simSlot ?? selectedSimSlot
        ])
    }

    func answerCall() {
        RingtonePlayer.shared.stopRinging()
        callKit.answerFromAppIfPending()
        sendCommand(["type": "call_action", "action": "answer"])
    }

    func hangupCall() {
        RingtonePlayer.shared.stopRinging()
        recentlyEndedCallId = activeCall.callId
        recentlyEndedAt = Date()
        sendCommand(["type": "call_action", "action": "hangup"])
        callKit.forceEndFromApp()
        voiceEngine.stop()
        activeCall = .idle
        showCallSheet = false
        iphoneSpeakerOn = false
    }

    func toggleSpeaker() {
        activeCall.speaker.toggle()
        sendCommand([
            "type": "call_action",
            "action": "speaker",
            "enabled": activeCall.speaker
        ])
    }

    func setCallMute(_ muted: Bool) {
        voiceEngine.isMicMuted = muted
        sendCommand([
            "type": "call_action",
            "action": "mute",
            "enabled": muted
        ])
    }

    func setCallHold(_ held: Bool) {
        sendCommand([
            "type": "call_action",
            "action": "hold",
            "enabled": held
        ])
    }

    func sendDtmf(_ digit: String) {
        sendCommand([
            "type": "call_action",
            "action": "dtmf",
            "digit": digit
        ])
    }

    func toggleIphoneSpeaker() {
        iphoneSpeakerOn.toggle()
        voiceEngine.setIphoneSpeaker(iphoneSpeakerOn)
    }

    func toggleAmbientAudioStream() {
        let next = !activeCall.audioStream
        activeCall.audioStream = next
        if next {
            voiceEngine.start(useIphoneSpeaker: iphoneSpeakerOn)
        } else {
            voiceEngine.stop()
        }
        sendCommand([
            "type": "call_action",
            "action": "audio_stream",
            "enabled": next
        ])
    }

    func toggleAudioTest() {
        isAudioTestActive.toggle()
        if isAudioTestActive {
            iphoneSpeakerOn = true
            voiceEngine.start(useIphoneSpeaker: true, forceRestart: true)
            sendCommand(["type": "audio_test", "enabled": true])
        } else {
            voiceEngine.stop()
            sendCommand(["type": "audio_test", "enabled": false])
        }
    }

    // MARK: - Inbound Protocol Handler

    private func handleIncomingJson(_ dict: [String: Any], fromBle: Bool) {
        guard let type = dict["type"] as? String else { return }

        switch type {
        case "auth_result", "status":
            let ok = (dict["ok"] as? Bool) ?? true
            if !ok {
                lastError = (dict["error"] as? String) ?? "خطای احراز هویت رمز پین"
                return
            }
            lastError = nil
            if let dev = dict["deviceName"] as? String, !dev.isEmpty {
                androidDeviceName = dev
            }
            if let bat = dict["battery"] as? Int {
                androidBattery = bat
            }
            if let simsArr = dict["sims"] as? [[String: Any]] {
                let parsed = simsArr.compactMap { item -> SimCardModel? in
                    guard let slot = item["slot"] as? Int else { return nil }
                    let subId = item["subId"] as? Int ?? -1
                    let carrier = item["carrier"] as? String ?? "سیم \(slot + 1)"
                    return SimCardModel(slot: slot, subId: subId, carrier: carrier)
                }
                if !parsed.isEmpty { sims = parsed }
            }
            if let callDict = dict["activeCall"] as? [String: Any] {
                processCallState(callDict)
            }
            if type == "auth_result" {
                requestFullSync()
            }

        case "call_state":
            processCallState(dict)

        case "dial_result":
            let ok = (dict["ok"] as? Bool) ?? false
            if !ok {
                lastError = "خطا در شماره‌گیری روی گوشی اندروید (مجوز تماس یا باز کردن صفحه در پس‌زمینه را بررسی کنید)"
                voiceEngine.stop()
                callKit.forceEndFromApp()
                activeCall = .idle
                showCallSheet = false
            }

        case "sms_sent":
            let ok = (dict["ok"] as? Bool) ?? false
            if ok {
                lastError = nil
                DispatchQueue.main.asyncAfter(deadline: .now() + 1.0) { [weak self] in
                    self?.requestFullSync(force: true)
                }
            } else {
                lastError = (dict["error"] as? String) ?? "خطا در ارسال پیامک از سیم‌کارت اندروید"
            }

        case "sms_incoming":
            let address = dict["address"] as? String ?? "Unknown"
            let body = dict["body"] as? String ?? ""
            let ts = (dict["timestamp"] as? Double) ?? (Date().timeIntervalSince1970 * 1000)
            let dedupKey = "\(address)|\(Int(ts / 2000))|\(body.prefix(24))"
            guard !recentSmsKeys.contains(dedupKey) else { return }
            recentSmsKeys.insert(dedupKey)

            let contactName = dict["contactName"] as? String
            let otp = dict["otp"] as? String
            let simSlot = dict["simSlot"] as? Int ?? 0
            let threadId = dict["threadId"] as? String ?? ""

            let newThread = SmsThreadModel(
                threadId: threadId,
                address: address,
                contactName: contactName,
                lastBody: body,
                timestamp: ts,
                unread: true,
                otp: otp
            )
            smsThreads.removeAll { $0.address == address }
            smsThreads.insert(newThread, at: 0)

            currentThreadMessages.append(
                SmsMessageModel(
                    id: dict["id"] as? String ?? UUID().uuidString,
                    address: address,
                    body: body,
                    timestamp: ts,
                    outgoing: false,
                    otp: otp
                )
            )

            NotificationHelper.shared.showIncomingSmsNotification(
                senderTitle: contactName ?? address,
                address: address,
                body: body,
                simSlot: simSlot,
                otp: otp
            )

        case "sync_data":
            if let threadsRaw = dict["threads"] as? [[String: Any]] {
                smsThreads = threadsRaw.map { item in
                    SmsThreadModel(
                        threadId: item["threadId"] as? String ?? "",
                        address: item["address"] as? String ?? "",
                        contactName: item["contactName"] as? String,
                        lastBody: item["lastBody"] as? String ?? "",
                        timestamp: (item["timestamp"] as? Double) ?? 0,
                        unread: (item["unread"] as? Bool) ?? false,
                        otp: item["otp"] as? String
                    )
                }
            }
            if let callsRaw = dict["callLogs"] as? [[String: Any]] {
                callLogs = callsRaw.map { item in
                    CallLogModel(
                        id: item["id"] as? String ?? UUID().uuidString,
                        number: item["number"] as? String ?? "",
                        contactName: item["contactName"] as? String,
                        callType: item["callType"] as? String ?? "other",
                        timestamp: (item["timestamp"] as? Double) ?? 0,
                        durationSec: (item["durationSec"] as? Int) ?? 0
                    )
                }
            }
            if let contactsRaw = dict["contacts"] as? [[String: Any]] {
                contacts = contactsRaw.compactMap { item in
                    guard let name = item["name"] as? String,
                          let number = item["number"] as? String else { return nil }
                    return ContactModel(name: name, number: number)
                }
            }

        case "thread_messages":
            if let msgsRaw = dict["messages"] as? [[String: Any]] {
                currentThreadMessages = msgsRaw.map { item in
                    SmsMessageModel(
                        id: item["id"] as? String ?? UUID().uuidString,
                        address: item["address"] as? String ?? "",
                        body: item["body"] as? String ?? "",
                        timestamp: (item["timestamp"] as? Double) ?? 0,
                        outgoing: (item["outgoing"] as? Bool) ?? false,
                        otp: item["otp"] as? String
                    )
                }
            }

        default:
            break
        }
    }

    private func processCallState(_ dict: [String: Any]) {
        let state = dict["state"] as? String ?? "idle"
        let callId = dict["callId"] as? String ?? UUID().uuidString
        // Ignore stale in-flight packets for a call the user just hung up locally
        if !callId.isEmpty && callId == recentlyEndedCallId && Date().timeIntervalSince(recentlyEndedAt) < 3.5 && state != "idle" && state != "ended" {
            return
        }

        let audioOn = dict["audioStream"] as? Bool ?? false
        let model = ActiveCallModel(
            callId: callId,
            state: state,
            number: dict["number"] as? String ?? "",
            contactName: dict["contactName"] as? String,
            simSlot: dict["simSlot"] as? Int ?? 0,
            speaker: dict["speaker"] as? Bool ?? false,
            muted: dict["muted"] as? Bool ?? false,
            hold: dict["hold"] as? Bool ?? false,
            audioStream: audioOn
        )

        let prevState = activeCall.state
        activeCall = model
        callKit.handleRemoteCallState(model)

        if state == "ringing" {
            RingtonePlayer.shared.startRinging()
        } else {
            RingtonePlayer.shared.stopRinging()
        }

        if state == "active" && audioOn {
            isAudioTestActive = false
            voiceEngine.start(useIphoneSpeaker: iphoneSpeakerOn)
        } else if !isAudioTestActive && (state == "idle" || state == "ended" || !audioOn) {
            voiceEngine.stop()
        }

        if state == "ringing" || state == "dialing" || state == "active" {
            if lastShownCallId != callId || prevState != state {
                lastShownCallId = callId
                showCallSheet = true
            }
        } else {
            lastShownCallId = ""
            showCallSheet = false
            iphoneSpeakerOn = false
            if state == "ended" {
                activeCall = .idle
                DispatchQueue.main.asyncAfter(deadline: .now() + 1.5) { [weak self] in
                    self?.requestFullSync(force: true)
                }
            }
        }
    }
}
