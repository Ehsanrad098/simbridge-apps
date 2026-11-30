package com.simbridge.host.protocol

import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

object ProtocolConstants {
    const val DEFAULT_PORT = 8765
    const val MDNS_SERVICE_TYPE = "_simbridge._tcp."
    const val MDNS_SERVICE_NAME = "SimBridge-Android"

    val BLE_SERVICE_UUID: UUID = UUID.fromString("7B4A1000-9F2C-4E81-B5D0-31E8A9C00001")
    val BLE_EVENT_CHAR_UUID: UUID = UUID.fromString("7B4A1001-9F2C-4E81-B5D0-31E8A9C00001")
    val BLE_COMMAND_CHAR_UUID: UUID = UUID.fromString("7B4A1002-9F2C-4E81-B5D0-31E8A9C00001")
    val BLE_L2CAP_PSM_CHAR_UUID: UUID = UUID.fromString("7B4A1003-9F2C-4E81-B5D0-31E8A9C00001")
    val BLE_HOST_INFO_CHAR_UUID: UUID = UUID.fromString("7B4A1004-9F2C-4E81-B5D0-31E8A9C00001")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val FLAG_UTF8_JSON: Byte = 0x01
    const val L2CAP_FRAME_MAGIC: Int = 0xA5
}

object OtpExtractor {
    private val persianDigits = charArrayOf('۰', '۱', '۲', '۳', '۴', '۵', '۶', '۷', '۸', '۹')
    private val arabicDigits = charArrayOf('٠', '١', '٢', '٣', '٤', '٥', '٦', '٧', '٨', '٩')

    fun normalizeDigits(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            val pIdx = persianDigits.indexOf(ch)
            if (pIdx >= 0) {
                sb.append(('0'.code + pIdx).toChar())
                continue
            }
            val aIdx = arabicDigits.indexOf(ch)
            if (aIdx >= 0) {
                sb.append(('0'.code + aIdx).toChar())
                continue
            }
            sb.append(ch)
        }
        return sb.toString()
    }

    /**
     * Extracts 4 to 8 digit OTP / Bank Dynamic Passwords (رمز پویا) from Persian & English SMS.
     */
    fun extractOtp(body: String): String? {
        val normalized = normalizeDigits(body)
        val hasKeyword = Regex(
            "(رمز|پویا|کد|تایید|تأیید|ورود|اعتبارسنجی|code|otp|pin|pass|verify|verification)",
            RegexOption.IGNORE_CASE
        ).containsMatchIn(normalized)

        // Contextual match after keywords like "رمز دوم خرید شما: 482910" or "کد تایید ورود شما: 54321"
        val contextualRegex = Regex(
            "(?:رمز\\s*دوم|رمز\\s*پویا|رمز|کد\\s*تایید|کد\\s*تأیید|کد|code|otp|pin)[^0-9\\n]{0,30}?[:\\s\\-]+([0-9]{4,8})\\b",
            RegexOption.IGNORE_CASE
        )
        contextualRegex.find(normalized)?.groupValues?.getOrNull(1)?.let { return it }

        if (!hasKeyword) return null

        // Fallback: standalone 4–8 digit token (excluding long card numbers / amounts with commas)
        val standaloneRegex = Regex("(?<![0-9,/\\-])([0-9]{4,8})(?![0-9,/\\-])")
        return standaloneRegex.findAll(normalized)
            .map { it.groupValues[1] }
            .firstOrNull()
    }
}

class BleChunker {
    private val rollingMsgId = AtomicInteger(0)

    private data class PartialMessage(
        val totalChunks: Int,
        val chunks: Array<ByteArray?>,
        val createdAtMs: Long = System.currentTimeMillis()
    ) {
        var receivedCount: Int = 0
    }

    private val inboundBuffers = ConcurrentHashMap<String, PartialMessage>()

    fun encode(jsonText: String, maxPayloadPerPacket: Int = 160): List<ByteArray> {
        val rawBytes = jsonText.toByteArray(StandardCharsets.UTF_8)
        val chunkPayloadSize = maxPayloadPerPacket.coerceIn(16, 480)
        val totalChunks = ((rawBytes.size + chunkPayloadSize - 1) / chunkPayloadSize).coerceAtLeast(1)
        require(totalChunks <= 255) { "BLE payload exceeds 255 chunks (${rawBytes.size} bytes)" }

        val msgId = (rollingMsgId.getAndIncrement() and 0xFF).toByte()
        val packets = ArrayList<ByteArray>(totalChunks)

        var offset = 0
        var chunkIndex = 0
        while (chunkIndex < totalChunks) {
            val end = (offset + chunkPayloadSize).coerceAtMost(rawBytes.size)
            val sliceLen = end - offset
            val packet = ByteArray(4 + sliceLen)
            packet[0] = msgId
            packet[1] = (chunkIndex and 0xFF).toByte()
            packet[2] = (totalChunks and 0xFF).toByte()
            packet[3] = ProtocolConstants.FLAG_UTF8_JSON
            if (sliceLen > 0) {
                System.arraycopy(rawBytes, offset, packet, 4, sliceLen)
            }
            packets.add(packet)
            offset = end
            chunkIndex++
        }
        return packets
    }

    fun decodeChunk(deviceAddress: String, packet: ByteArray): String? {
        if (packet.size < 4) return null
        val msgId = packet[0].toInt() and 0xFF
        val chunkIndex = packet[1].toInt() and 0xFF
        val totalChunks = packet[2].toInt() and 0xFF
        if (totalChunks == 0 || chunkIndex >= totalChunks) return null

        val slice = packet.copyOfRange(4, packet.size)
        if (totalChunks == 1) {
            return String(slice, StandardCharsets.UTF_8)
        }

        pruneStaleBuffers()
        val key = "$deviceAddress:$msgId"
        val partial = inboundBuffers.computeIfAbsent(key) {
            PartialMessage(totalChunks, arrayOfNulls(totalChunks))
        }

        synchronized(partial) {
            if (partial.totalChunks != totalChunks) {
                inboundBuffers.remove(key)
                return null
            }
            if (partial.chunks[chunkIndex] == null) {
                partial.chunks[chunkIndex] = slice
                partial.receivedCount++
            }
            if (partial.receivedCount == totalChunks) {
                inboundBuffers.remove(key)
                val totalLen = partial.chunks.sumOf { it?.size ?: 0 }
                val merged = ByteArray(totalLen)
                var pos = 0
                for (part in partial.chunks) {
                    if (part != null) {
                        System.arraycopy(part, 0, merged, pos, part.size)
                        pos += part.size
                    }
                }
                return String(merged, StandardCharsets.UTF_8)
            }
        }
        return null
    }

    private fun pruneStaleBuffers() {
        val now = System.currentTimeMillis()
        inboundBuffers.entries.removeIf { now - it.value.createdAtMs > 15_000L }
    }
}
