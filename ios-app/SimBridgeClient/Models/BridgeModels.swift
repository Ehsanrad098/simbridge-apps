import Foundation
import CoreBluetooth

enum BridgeUUIDs {
    static let service = CBUUID(string: "7B4A1000-9F2C-4E81-B5D0-31E8A9C00001")
    static let eventNotify = CBUUID(string: "7B4A1001-9F2C-4E81-B5D0-31E8A9C00001")
    static let commandWrite = CBUUID(string: "7B4A1002-9F2C-4E81-B5D0-31E8A9C00001")
    static let l2capPsm = CBUUID(string: "7B4A1003-9F2C-4E81-B5D0-31E8A9C00001")
    static let hostInfo = CBUUID(string: "7B4A1004-9F2C-4E81-B5D0-31E8A9C00001")
    static let bonjourType = "_simbridge._tcp"
    static let defaultPort: Int = 8765
    static let l2capMagic: UInt8 = 0xA5
}

struct SimCardModel: Identifiable, Hashable {
    var id: Int { slot }
    let slot: Int
    let subId: Int
    let carrier: String
}

struct SmsThreadModel: Identifiable, Hashable {
    var id: String { threadId.isEmpty ? address : threadId }
    var threadId: String
    var address: String
    var contactName: String?
    var lastBody: String
    var timestamp: TimeInterval
    var unread: Bool
    var otp: String?

    var displayTitle: String {
        if let name = contactName, !name.isEmpty { return name }
        return address
    }
}

struct SmsMessageModel: Identifiable, Hashable {
    let id: String
    let address: String
    let body: String
    let timestamp: TimeInterval
    let outgoing: Bool
    let otp: String?
}

struct CallLogModel: Identifiable, Hashable {
    let id: String
    let number: String
    let contactName: String?
    let callType: String
    let timestamp: TimeInterval
    let durationSec: Int

    var displayTitle: String {
        if let name = contactName, !name.isEmpty { return name }
        return number
    }
}

struct ContactModel: Identifiable, Hashable {
    var id: String { "\(name)|\(number)" }
    let name: String
    let number: String
}

struct ActiveCallModel: Equatable {
    var callId: String
    var state: String // "idle", "ringing", "dialing", "active", "ended"
    var number: String
    var contactName: String?
    var simSlot: Int
    var speaker: Bool
    var muted: Bool
    var hold: Bool
    var audioStream: Bool

    var displayTitle: String {
        if let name = contactName, !name.isEmpty { return name }
        return number.isEmpty ? "ناشناس" : number
    }

    static let idle = ActiveCallModel(
        callId: "",
        state: "idle",
        number: "",
        contactName: nil,
        simSlot: 0,
        speaker: false,
        muted: false,
        hold: false,
        audioStream: false
    )
}

enum DigitNormalizer {
    private static let map: [Character: Character] = [
        "۰": "0", "۱": "1", "۲": "2", "۳": "3", "۴": "4",
        "۵": "5", "۶": "6", "۷": "7", "۸": "8", "۹": "9",
        "٠": "0", "١": "1", "٢": "2", "٣": "3", "٤": "4",
        "٥": "5", "٦": "6", "٧": "7", "٨": "8", "٩": "9"
    ]

    static func normalize(_ text: String) -> String {
        String(text.map { map[$0] ?? $0 })
    }
}

/// 4-byte BLE Chunk Encoder & Reassembler matching Android Host BleChunker
final class BleChunkCodec {
    private var rollingMsgId: UInt8 = 0

    private struct PartialBuffer {
        let totalChunks: Int
        var parts: [Int: Data]
        let createdAt: Date
    }

    private var buffers: [UInt8: PartialBuffer] = [:]

    func encode(jsonString: String, maxPayloadBytes: Int = 150) -> [Data] {
        let utf8 = Data(jsonString.utf8)
        let sliceSize = max(16, min(maxPayloadBytes, 480))
        let totalChunks = max(1, (utf8.count + sliceSize - 1) / sliceSize)
        guard totalChunks <= 255 else { return [] }

        let msgId = rollingMsgId
        rollingMsgId &+= 1

        var packets: [Data] = []
        packets.reserveCapacity(totalChunks)

        for idx in 0..<totalChunks {
            let start = idx * sliceSize
            let end = min(start + sliceSize, utf8.count)
            var packet = Data(capacity: 4 + (end - start))
            packet.append(msgId)
            packet.append(UInt8(idx))
            packet.append(UInt8(totalChunks))
            packet.append(0x01) // UTF-8 JSON flag
            if end > start {
                packet.append(utf8.subdata(in: start..<end))
            }
            packets.append(packet)
        }
        return packets
    }

    func decode(packet: Data) -> String? {
        guard packet.count >= 4 else { return nil }
        let msgId = packet[packet.startIndex]
        let chunkIndex = Int(packet[packet.startIndex + 1])
        let totalChunks = Int(packet[packet.startIndex + 2])
        guard totalChunks > 0, chunkIndex < totalChunks else { return nil }

        let payload = packet.subdata(in: (packet.startIndex + 4)..<packet.endIndex)
        if totalChunks == 1 {
            return String(data: payload, encoding: .utf8)
        }

        pruneExpired()
        var entry = buffers[msgId] ?? PartialBuffer(totalChunks: totalChunks, parts: [:], createdAt: Date())
        if entry.totalChunks != totalChunks {
            buffers.removeValue(forKey: msgId)
            return nil
        }

        entry.parts[chunkIndex] = payload
        if entry.parts.count == totalChunks {
            buffers.removeValue(forKey: msgId)
            var merged = Data()
            for i in 0..<totalChunks {
                if let slice = entry.parts[i] {
                    merged.append(slice)
                }
            }
            return String(data: merged, encoding: .utf8)
        } else {
            buffers[msgId] = entry
            return nil
        }
    }

    private func pruneExpired() {
        let now = Date()
        buffers = buffers.filter { now.timeIntervalSince($0.value.createdAt) < 15.0 }
    }
}
