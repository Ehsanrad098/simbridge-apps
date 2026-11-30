import Foundation
import Darwin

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
    private(set) var isSocketOpen: Bool = false

    var onConnectionChanged: ((Bool, String) -> Void)?
    var onHostsDiscovered: (([DiscoveredHost]) -> Void)?
    var onJsonReceived: (([String: Any]) -> Void)?
    var onAudioMuLawReceived: ((Data) -> Void)?

    private var discovered: [DiscoveredHost] = []

    override init() {
        super.init()
        let config = URLSessionConfiguration.default
        config.waitsForConnectivity = false
        config.timeoutIntervalForRequest = 6.0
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

    /// Probes candidate Android IPs (from BLE hostInfo or iPhone Wi-Fi subnet gateway .1) via /health
    func probeCandidateHost(_ host: String, port: Int, onReachable: @escaping (String, Int) -> Void) {
        let clean = host.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty, clean != "0.0.0.0",
              let url = URL(string: "http://\(clean):\(port)/health") else { return }
        var req = URLRequest(url: url)
        req.timeoutInterval = 2.0
        urlSession.dataTask(with: req) { data, resp, err in
            guard err == nil,
                  let http = resp as? HTTPURLResponse, http.statusCode == 200,
                  let data = data,
                  let text = String(data: data, encoding: .utf8),
                  text.contains("SimBridge") else {
                return
            }
            DispatchQueue.main.async {
                onReachable(clean, port)
            }
        }.resume()
    }

    /// Detects the likely Android Hotspot gateway IP (.1) from iPhone's en0 Wi-Fi interface.
    static func detectWifiGatewayCandidate() -> String? {
        var ifaddr: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&ifaddr) == 0, let firstAddr = ifaddr else { return nil }
        defer { freeifaddrs(ifaddr) }

        var ptr: UnsafeMutablePointer<ifaddrs>? = firstAddr
        while let current = ptr {
            let flags = Int32(current.pointee.ifa_flags)
            let addr = current.pointee.ifa_addr
            if (flags & IFF_UP) != 0, (flags & IFF_LOOPBACK) == 0,
               let addr = addr, addr.pointee.sa_family == UInt8(AF_INET) {
                let name = String(cString: current.pointee.ifa_name)
                if name == "en0" {
                    var hostname = [CChar](repeating: 0, count: Int(NI_MAXHOST))
                    if getnameinfo(addr, socklen_t(addr.pointee.sa_len), &hostname, socklen_t(hostname.count), nil, 0, NI_NUMERICHOST) == 0 {
                        let ip = String(cString: hostname)
                        let comps = ip.split(separator: ".")
                        if comps.count == 4 {
                            return "\(comps[0]).\(comps[1]).\(comps[2]).1"
                        }
                    }
                }
            }
            ptr = current.pointee.ifa_next
        }
        return nil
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
        isSocketOpen = false
        pingTimer?.invalidate()
        pingTimer = nil
        webSocketTask?.cancel(with: .goingAway, reason: nil)
        webSocketTask = nil
        onConnectionChanged?(false, "قطع")
    }

    var isConnected: Bool {
        isSocketOpen && webSocketTask?.state == .running
    }

    @discardableResult
    func sendJson(_ dict: [String: Any], onFailure: (() -> Void)? = nil) -> Bool {
        guard isConnected,
              let task = webSocketTask,
              let data = try? JSONSerialization.data(withJSONObject: dict),
              let str = String(data: data, encoding: .utf8) else {
            onFailure?()
            return false
        }
        task.send(.string(str)) { [weak self] error in
            if error != nil {
                DispatchQueue.main.async {
                    self?.isSocketOpen = false
                    self?.onConnectionChanged?(false, "ارتباط وای‌فای قطع شد")
                    onFailure?()
                }
            }
        }
        return true
    }

    func sendAudioMuLaw(_ mulaw: Data) {
        guard isConnected else { return }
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
        isSocketOpen = false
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

        pingTimer = Timer.scheduledTimer(withTimeInterval: 15.0, repeats: true) { [weak self] _ in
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
                self.isSocketOpen = false
                self.onConnectionChanged?(false, "ارتباط وای‌فای قطع شد")
                if self.shouldReconnect {
                    DispatchQueue.main.asyncAfter(deadline: .now() + 3.5) { [weak self] in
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
        guard webSocketTask === self.webSocketTask else { return }
        isSocketOpen = true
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
        guard webSocketTask === self.webSocketTask else { return }
        isSocketOpen = false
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
