import Foundation

struct DiscoveredHost: Identifiable, Hashable {
    var id: String { "\(host):\(port)" }
    let name: String
    let host: String
    let port: Int
}

final class WifiSocketService: NSObject, NetServiceBrowserDelegate, NetServiceDelegate, URLSessionWebSocketDelegate {
    private var browser: NetServiceBrowser?
    private var resolvingServices: [NetService] = []

    private var urlSession: URLSession!
    private var webSocketTask: URLSessionWebSocketTask?
    private var pingTimer: Timer?
    private let audioSendQueue = DispatchQueue(label: "com.simbridge.client.wsaudio", qos: .userInteractive)
    private var pendingAudioFrames = 0
    private let audioQueueLock = NSLock()

    private var currentHost: String = ""
    private var currentPort: Int = BridgeUUIDs.defaultPort
    private var currentPin: String = "1234"
    private var shouldReconnect: Bool = false

    var onConnectionChanged: ((Bool, String) -> Void)?
    var onHostsDiscovered: (([DiscoveredHost]) -> Void)?
    var onJsonReceived: (([String: Any]) -> Void)?
    var onAudioMuLawReceived: ((Data) -> Void)?

    private var discovered: [DiscoveredHost] = []

    override init() {
        super.init()
        let config = URLSessionConfiguration.default
        config.waitsForConnectivity = false
        self.urlSession = URLSession(configuration: config, delegate: self, delegateQueue: .main)
    }

    func startBonjourDiscovery() {
        browser?.stop()
        resolvingServices.removeAll()
        discovered.removeAll()

        let b = NetServiceBrowser()
        b.delegate = self
        b.searchForServices(ofType: "_simbridge._tcp.", inDomain: "local.")
        browser = b
    }

    func connect(host: String, port: Int, pin: String) {
        let cleanHost = host.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleanHost.isEmpty else { return }

        currentHost = cleanHost
        currentPort = port
        currentPin = DigitNormalizer.normalize(pin)
        shouldReconnect = true

        openSocket()
    }

    func disconnect() {
        shouldReconnect = false
        pingTimer?.invalidate()
        pingTimer = nil
        webSocketTask?.cancel(with: .goingAway, reason: nil)
        webSocketTask = nil
        onConnectionChanged?(false, "قطع")
    }

    var isConnected: Bool {
        webSocketTask?.state == .running
    }

    func sendJson(_ dict: [String: Any]) {
        guard let task = webSocketTask,
              task.state == .running,
              let data = try? JSONSerialization.data(withJSONObject: dict),
              let str = String(data: data, encoding: .utf8) else {
            return
        }
        task.send(.string(str)) { _ in }
    }

    func sendAudioMuLaw(_ mulaw: Data) {
        audioQueueLock.lock()
        if pendingAudioFrames >= 4 {
            audioQueueLock.unlock()
            return
        }
        pendingAudioFrames += 1
        audioQueueLock.unlock()

        audioSendQueue.async { [weak self] in
            guard let self = self else { return }
            self.sendJson([
                "type": "audio_mulaw",
                "b64": mulaw.base64EncodedString()
            ])
            self.audioQueueLock.lock()
            self.pendingAudioFrames = max(0, self.pendingAudioFrames - 1)
            self.audioQueueLock.unlock()
        }
    }

    private func openSocket() {
        webSocketTask?.cancel()
        pingTimer?.invalidate()

        let encodedPin = currentPin.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? currentPin
        guard let url = URL(string: "ws://\(currentHost):\(currentPort)/ws?pin=\(encodedPin)") else {
            onConnectionChanged?(false, "آدرس IP نامعتبر است")
            return
        }

        onConnectionChanged?(false, "در حال اتصال به \(currentHost)...")
        let task = urlSession.webSocketTask(with: url)
        task.maximumMessageSize = 4 * 1024 * 1024
        webSocketTask = task
        task.resume()
        listenNextMessage()

        pingTimer = Timer.scheduledTimer(withTimeInterval: 20.0, repeats: true) { [weak self] _ in
            self?.sendJson(["type": "ping"])
        }
    }

    private func listenNextMessage() {
        webSocketTask?.receive { [weak self] result in
            guard let self = self else { return }
            switch result {
            case .success(let message):
                if case .string(let text) = message,
                   let data = text.data(using: .utf8),
                   let dict = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] {
                    if dict["type"] as? String == "audio_mulaw",
                       let b64 = dict["b64"] as? String,
                       let audioData = Data(base64Encoded: b64) {
                        self.onAudioMuLawReceived?(audioData)
                    } else {
                        self.onJsonReceived?(dict)
                    }
                }
                self.listenNextMessage()

            case .failure:
                self.onConnectionChanged?(false, "ارتباط وای‌فای قطع شد")
                if self.shouldReconnect {
                    DispatchQueue.main.asyncAfter(deadline: .now() + 4.0) { [weak self] in
                        guard let self = self, self.shouldReconnect else { return }
                        self.openSocket()
                    }
                }
            }
        }
    }

    // MARK: - URLSessionWebSocketDelegate

    func urlSession(
        _ session: URLSession,
        webSocketTask: URLSessionWebSocketTask,
        didOpenWithProtocol protocol: String?
    ) {
        onConnectionChanged?(true, "متصل به \(currentHost)")
        sendJson([
            "type": "auth",
            "pin": currentPin,
            "clientName": "iPhone-WiFi"
        ])
    }

    func urlSession(
        _ session: URLSession,
        webSocketTask: URLSessionWebSocketTask,
        didCloseWith closeCode: URLSessionWebSocketTask.CloseCode,
        reason: Data?
    ) {
        onConnectionChanged?(false, "قطع")
    }

    // MARK: - Bonjour NetServiceBrowserDelegate

    func netServiceBrowser(_ browser: NetServiceBrowser, didFind service: NetService, moreComing: Bool) {
        resolvingServices.append(service)
        service.delegate = self
        service.resolve(withTimeout: 5.0)
    }

    func netServiceDidResolveAddress(_ sender: NetService) {
        guard let addresses = sender.addresses else { return }
        for addrData in addresses {
            if let ipv4 = extractIPv4(from: addrData) {
                let item = DiscoveredHost(name: sender.name, host: ipv4, port: sender.port)
                if !discovered.contains(item) {
                    discovered.append(item)
                    onHostsDiscovered?(discovered)
                }
                break
            }
        }
    }

    private func extractIPv4(from data: Data) -> String? {
        return data.withUnsafeBytes { rawBuffer -> String? in
            guard let base = rawBuffer.baseAddress else { return nil }
            let family = base.assumingMemoryBound(to: sockaddr.self).pointee.sa_family
            guard family == sa_family_t(AF_INET) else { return nil }
            var addr = base.assumingMemoryBound(to: sockaddr_in.self).pointee.sin_addr
            var buffer = [CChar](repeating: 0, count: Int(INET_ADDRSTRLEN))
            guard inet_ntop(AF_INET, &addr, &buffer, socklen_t(INET_ADDRSTRLEN)) != nil else {
                return nil
            }
            return String(cString: buffer)
        }
    }
}
