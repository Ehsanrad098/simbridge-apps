import Foundation
import CoreBluetooth

final class BleCentralService: NSObject, CBCentralManagerDelegate, CBPeripheralDelegate, StreamDelegate {
    private var centralManager: CBCentralManager?
    private var connectedPeripheral: CBPeripheral?
    private var eventChar: CBCharacteristic?
    private var commandChar: CBCharacteristic?
    private var l2capChannel: CBL2CAPChannel?
    private let l2capQueue = DispatchQueue(label: "com.simbridge.client.l2cap", qos: .userInteractive)
    private var inboundL2capBuffer = Data()

    // Sequential acknowledged BLE write queue so packets never drop or exceed 20-byte limit
    private var writeQueue: [Data] = []
    private var isWriting: Bool = false

    private let chunkCodec = BleChunkCodec()
    private var currentPin: String = "1234"

    var onStateChanged: ((Bool, String) -> Void)?
    var onJsonReceived: (([String: Any]) -> Void)?
    var onAudioMuLawReceived: ((Data) -> Void)?
    var onHostInfoDiscovered: ((String, Int) -> Void)?

    func startScanning(pin: String) {
        self.currentPin = DigitNormalizer.normalize(pin)
        if centralManager == nil {
            centralManager = CBCentralManager(
                delegate: self,
                queue: .main,
                options: [
                    CBCentralManagerOptionShowPowerAlertKey: true
                ]
            )
            return
        }
        guard let central = centralManager, central.state == .poweredOn else { return }

        if let existing = connectedPeripheral, existing.state == .connected {
            authenticateOverBle()
            return
        }

        let known = central.retrieveConnectedPeripherals(withServices: [BridgeUUIDs.service])
        if let first = known.first {
            connectToPeripheral(first)
            return
        }

        onStateChanged?(false, "در حال جستجوی بلوتوث اندروید...")
        central.scanForPeripherals(
            withServices: [BridgeUUIDs.service],
            options: [CBCentralManagerScanOptionAllowDuplicatesKey: false]
        )
    }

    func stop() {
        closeL2capChannel()
        writeQueue.removeAll()
        isWriting = false
        centralManager?.stopScan()
        if let p = connectedPeripheral {
            centralManager?.cancelPeripheralConnection(p)
        }
        connectedPeripheral = nil
        eventChar = nil
        commandChar = nil
        onStateChanged?(false, "قطع")
    }

    var isReady: Bool {
        connectedPeripheral?.state == .connected && commandChar != nil
    }

    var isL2capAudioReady: Bool {
        l2capChannel != nil
    }

    func sendJson(_ dict: [String: Any]) {
        guard let peripheral = connectedPeripheral,
              peripheral.state == .connected,
              commandChar != nil,
              let data = try? JSONSerialization.data(withJSONObject: dict),
              let jsonStr = String(data: data, encoding: .utf8) else {
            return
        }

        // Match chunk size strictly to .withResponse limit so CoreBluetooth never drops packets!
        let maxWrite = max(16, min(peripheral.maximumWriteValueLength(for: .withResponse) - 4, 150))
        let packets = chunkCodec.encode(jsonString: jsonStr, maxPayloadBytes: maxWrite)
        writeQueue.append(contentsOf: packets)
        drainWriteQueue()
    }

    private func drainWriteQueue() {
        guard !isWriting,
              let peripheral = connectedPeripheral,
              peripheral.state == .connected,
              let cmdChar = commandChar,
              !writeQueue.isEmpty else {
            return
        }
        isWriting = true
        let nextPacket = writeQueue.removeFirst()
        peripheral.writeValue(nextPacket, for: cmdChar, type: .withResponse)
    }

    func sendAudioMuLaw(_ mulaw: Data) {
        guard !mulaw.isEmpty, let outStream = l2capChannel?.outputStream else { return }
        l2capQueue.async {
            let len = mulaw.count
            var frame = Data(capacity: 3 + len)
            frame.append(BridgeUUIDs.l2capMagic)
            frame.append(UInt8((len >> 8) & 0xFF))
            frame.append(UInt8(len & 0xFF))
            frame.append(mulaw)
            frame.withUnsafeBytes { rawPtr in
                guard let ptr = rawPtr.bindMemory(to: UInt8.self).baseAddress else { return }
                _ = outStream.write(ptr, maxLength: frame.count)
            }
        }
    }

    private func authenticateOverBle() {
        sendJson([
            "type": "auth",
            "pin": currentPin,
            "clientName": "iPhone-BLE"
        ])
    }

    private func connectToPeripheral(_ peripheral: CBPeripheral) {
        centralManager?.stopScan()
        connectedPeripheral = peripheral
        peripheral.delegate = self
        onStateChanged?(false, "در حال اتصال بلوتوث به \(peripheral.name ?? "اندروید")...")
        centralManager?.connect(peripheral, options: [
            CBConnectPeripheralOptionNotifyOnConnectionKey: true,
            CBConnectPeripheralOptionNotifyOnDisconnectionKey: true
        ])
    }

    private func closeL2capChannel() {
        l2capChannel?.inputStream.close()
        l2capChannel?.outputStream.close()
        l2capChannel = nil
        inboundL2capBuffer.removeAll()
    }

    // MARK: - CBCentralManagerDelegate

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        switch central.state {
        case .poweredOn:
            startScanning(pin: currentPin)
        case .poweredOff:
            onStateChanged?(false, "بلوتوث آیفون خاموش است")
        case .unauthorized:
            onStateChanged?(false, "دسترسی بلوتوث داده نشده")
        default:
            onStateChanged?(false, "بلوتوث در دسترس نیست")
        }
    }

    func centralManager(_ central: CBCentralManager, willRestoreState dict: [String: Any]) {
        if let peripherals = dict[CBCentralManagerRestoredStatePeripheralsKey] as? [CBPeripheral],
           let first = peripherals.first {
            connectedPeripheral = first
            first.delegate = self
            if first.state == .connected {
                first.discoverServices([BridgeUUIDs.service])
            } else {
                central.connect(first, options: nil)
            }
        }
    }

    func centralManager(
        _ central: CBCentralManager,
        didDiscover peripheral: CBPeripheral,
        advertisementData: [String: Any],
        rssi RSSI: NSNumber
    ) {
        connectToPeripheral(peripheral)
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        onStateChanged?(false, "کشف سرویس‌های بلوتوث...")
        peripheral.discoverServices([BridgeUUIDs.service])
    }

    func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        onStateChanged?(false, "خطا در اتصال بلوتوث")
        central.connect(peripheral, options: nil)
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        closeL2capChannel()
        writeQueue.removeAll()
        isWriting = false
        eventChar = nil
        commandChar = nil
        onStateChanged?(false, "بلوتوث قطع شد (در انتظار بازگشت...)")
        central.connect(peripheral, options: [
            CBConnectPeripheralOptionNotifyOnConnectionKey: true
        ])
    }

    // MARK: - CBPeripheralDelegate

    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        guard let services = peripheral.services else { return }
        for svc in services where svc.uuid == BridgeUUIDs.service {
            peripheral.discoverCharacteristics(
                [BridgeUUIDs.eventNotify, BridgeUUIDs.commandWrite, BridgeUUIDs.l2capPsm, BridgeUUIDs.hostInfo],
                for: svc
            )
        }
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        guard let chars = service.characteristics else { return }
        for ch in chars {
            if ch.uuid == BridgeUUIDs.eventNotify {
                eventChar = ch
                peripheral.setNotifyValue(true, for: ch)
            } else if ch.uuid == BridgeUUIDs.commandWrite {
                commandChar = ch
            } else if ch.uuid == BridgeUUIDs.l2capPsm || ch.uuid == BridgeUUIDs.hostInfo {
                peripheral.readValue(for: ch)
            }
        }
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateNotificationStateFor characteristic: CBCharacteristic, error: Error?) {
        guard characteristic.uuid == BridgeUUIDs.eventNotify else { return }
        if error == nil && characteristic.isNotifying && commandChar != nil {
            onStateChanged?(true, "متصل (BLE)")
            authenticateOverBle()
        }
    }

    func peripheral(_ peripheral: CBPeripheral, didWriteValueFor characteristic: CBCharacteristic, error: Error?) {
        isWriting = false
        drainWriteQueue()
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        if characteristic.uuid == BridgeUUIDs.l2capPsm {
            if let data = characteristic.value, data.count >= 2 {
                let psm = UInt16(data[data.startIndex]) | (UInt16(data[data.startIndex + 1]) << 8)
                if psm > 0 {
                    peripheral.openL2CAPChannel(CBL2CAPPSM(psm))
                }
            }
            return
        }

        if characteristic.uuid == BridgeUUIDs.hostInfo {
            if let data = characteristic.value,
               let text = String(data: data, encoding: .utf8) {
                let entries = text.split(separator: ",")
                for entry in entries {
                    let parts = entry.split(separator: ":")
                    if parts.count == 2,
                       let port = Int(parts[1]),
                       parts[0] != "0.0.0.0" {
                        onHostInfoDiscovered?(String(parts[0]), port)
                    }
                }
            }
            return
        }

        guard characteristic.uuid == BridgeUUIDs.eventNotify,
              let data = characteristic.value,
              let fullJson = chunkCodec.decode(packet: data),
              let jsonData = fullJson.data(using: .utf8),
              let dict = (try? JSONSerialization.jsonObject(with: jsonData)) as? [String: Any] else {
            return
        }
        onJsonReceived?(dict)
    }

    func peripheral(_ peripheral: CBPeripheral, didOpen channel: CBL2CAPChannel?, error: Error?) {
        guard let ch = channel, error == nil else { return }
        closeL2capChannel()
        l2capChannel = ch

        ch.inputStream.delegate = self
        ch.inputStream.schedule(in: .main, forMode: .common)
        ch.inputStream.open()
        ch.outputStream.open()
        onStateChanged?(true, "متصل (BLE + کانال صوتی L2CAP)")
    }

    // MARK: - StreamDelegate (BLE L2CAP Audio Frames)

    func stream(_ aStream: Stream, handle eventCode: Stream.Event) {
        if eventCode == .hasBytesAvailable, let input = aStream as? InputStream {
            var temp = [UInt8](repeating: 0, count: 1024)
            let read = input.read(&temp, maxLength: temp.count)
            if read > 0 {
                inboundL2capBuffer.append(temp, count: read)
                drainL2capFrames()
            }
        } else if eventCode == .endEncountered || eventCode == .errorOccurred {
            closeL2capChannel()
        }
    }

    private func drainL2capFrames() {
        while inboundL2capBuffer.count >= 3 {
            let start = inboundL2capBuffer.startIndex
            if inboundL2capBuffer[start] != BridgeUUIDs.l2capMagic {
                inboundL2capBuffer.removeFirst()
                continue
            }
            let len = (Int(inboundL2capBuffer[start + 1]) << 8) | Int(inboundL2capBuffer[start + 2])
            if len <= 0 || len > 2048 {
                inboundL2capBuffer.removeFirst()
                continue
            }
            guard inboundL2capBuffer.count >= 3 + len else { break }
            let frame = inboundL2capBuffer.subdata(in: (start + 3)..<(start + 3 + len))
            inboundL2capBuffer.removeSubrange(start..<(start + 3 + len))
            onAudioMuLawReceived?(frame)
        }
    }
}
