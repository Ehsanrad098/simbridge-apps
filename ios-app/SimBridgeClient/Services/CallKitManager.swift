import Foundation
import CallKit
import AVFoundation

final class CallKitManager: NSObject, CXProviderDelegate {
    private let provider: CXProvider
    private let callController = CXCallController()
    private var activeUUID: UUID?
    private var activeServerCallId: String?
    private var isOutgoingCall: Bool = false

    var onAnswerCall: (() -> Void)?
    var onEndCall: (() -> Void)?
    var onMuteChanged: ((Bool) -> Void)?
    var onHoldChanged: ((Bool) -> Void)?
    var onPlayDtmf: ((String) -> Void)?
    var onAudioSessionActivated: (() -> Void)?
    var onAudioSessionDeactivated: (() -> Void)?

    override init() {
        let config = CXProviderConfiguration()
        config.supportsVideo = false
        config.maximumCallsPerCallGroup = 1
        config.supportedHandleTypes = [.phoneNumber, .generic]
        config.includesCallsInRecents = true

        self.provider = CXProvider(configuration: config)
        super.init()
        self.provider.setDelegate(self, queue: .main)
    }

    func handleRemoteCallState(_ call: ActiveCallModel) {
        switch call.state {
        case "ringing":
            if activeServerCallId == call.callId, activeUUID != nil {
                return
            }
            // Clear any stale previous call before reporting new incoming call
            if let old = activeUUID {
                provider.reportCall(with: old, endedAt: Date(), reason: .remoteEnded)
            }
            let uuid = UUID(uuidString: call.callId) ?? UUID()
            activeUUID = uuid
            activeServerCallId = call.callId
            isOutgoingCall = false

            let update = CXCallUpdate()
            let handleValue = call.number.isEmpty ? "SimBridge" : call.number
            update.remoteHandle = CXHandle(type: .phoneNumber, value: handleValue)
            update.localizedCallerName = call.displayTitle
            update.hasVideo = false

            provider.reportNewIncomingCall(with: uuid, update: update) { [weak self] error in
                if error != nil {
                    self?.activeUUID = nil
                    self?.activeServerCallId = nil
                }
            }

        case "dialing":
            if activeUUID == nil {
                let uuid = UUID(uuidString: call.callId) ?? UUID()
                activeUUID = uuid
                activeServerCallId = call.callId
                isOutgoingCall = true
                let handle = CXHandle(type: .phoneNumber, value: call.number.isEmpty ? "Unknown" : call.number)
                let startAction = CXStartCallAction(call: uuid, handle: handle)
                startAction.contactIdentifier = call.displayTitle
                let tx = CXTransaction(action: startAction)
                callController.request(tx) { _ in }
                provider.reportOutgoingCall(with: uuid, startedConnectingAt: Date())
            }

        case "active":
            // Only report outgoing connection to CallKit for outgoing calls
            if isOutgoingCall, let uuid = activeUUID {
                provider.reportOutgoingCall(with: uuid, connectedAt: Date())
            }

        case "ended", "idle":
            if let uuid = activeUUID {
                provider.reportCall(with: uuid, endedAt: Date(), reason: .remoteEnded)
            }
            activeUUID = nil
            activeServerCallId = nil
            isOutgoingCall = false

        default:
            break
        }
    }

    func answerFromAppIfPending() {
        guard let uuid = activeUUID, !isOutgoingCall else { return }
        let ans = CXAnswerCallAction(call: uuid)
        let tx = CXTransaction(action: ans)
        callController.request(tx) { _ in }
    }

    func forceEndFromApp() {
        guard let uuid = activeUUID else { return }
        let endAction = CXEndCallAction(call: uuid)
        let tx = CXTransaction(action: endAction)
        callController.request(tx) { [weak self] _ in
            self?.provider.reportCall(with: uuid, endedAt: Date(), reason: .remoteEnded)
        }
        activeUUID = nil
        activeServerCallId = nil
        isOutgoingCall = false
    }

    // MARK: - CXProviderDelegate

    func providerDidReset(_ provider: CXProvider) {
        activeUUID = nil
        activeServerCallId = nil
        isOutgoingCall = false
    }

    func provider(_ provider: CXProvider, perform action: CXAnswerCallAction) {
        configureAudioSession()
        onAnswerCall?()
        action.fulfill()
    }

    func provider(_ provider: CXProvider, perform action: CXEndCallAction) {
        if activeUUID != nil {
            onEndCall?()
        }
        activeUUID = nil
        activeServerCallId = nil
        isOutgoingCall = false
        action.fulfill()
    }

    func provider(_ provider: CXProvider, perform action: CXSetMutedCallAction) {
        onMuteChanged?(action.isMuted)
        action.fulfill()
    }

    func provider(_ provider: CXProvider, perform action: CXSetHeldCallAction) {
        onHoldChanged?(action.isOnHold)
        action.fulfill()
    }

    func provider(_ provider: CXProvider, perform action: CXPlayDTMFCallAction) {
        onPlayDtmf?(action.digits)
        action.fulfill()
    }

    func provider(_ provider: CXProvider, perform action: CXStartCallAction) {
        configureAudioSession()
        action.fulfill()
    }

    func provider(_ provider: CXProvider, didActivate audioSession: AVAudioSession) {
        onAudioSessionActivated?()
    }

    func provider(_ provider: CXProvider, didDeactivate audioSession: AVAudioSession) {
        onAudioSessionDeactivated?()
    }

    private func configureAudioSession() {
        let session = AVAudioSession.sharedInstance()
        try? session.setCategory(.playAndRecord, mode: .voiceChat, options: [.allowBluetooth, .allowBluetoothA2DP, .mixWithOthers])
        try? session.setActive(true)
    }
}
