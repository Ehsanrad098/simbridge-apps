package com.simbridge.host.audio

import kotlin.math.min

/**
 * Standard ITU-T G.711 μ-law (PCMU) 8000 Hz telephony audio codec.
 * Compresses 16-bit PCM by 50% (8 KB/s at 8 kHz) with zero algorithmic delay,
 * allowing crystal-clear two-way voice over both Wi-Fi WebSocket and Bluetooth BLE L2CAP.
 */
object MuLawCodec {
    private const val BIAS = 0x84
    private const val CLIP = 32635

    private val decodeTable = ShortArray(256) { idx ->
        val u = idx.inv() and 0xFF
        val sign = u and 0x80
        val exponent = (u shr 4) and 0x07
        val mantissa = u and 0x0F
        var sample = ((mantissa shl 3) + BIAS) shl exponent
        sample -= BIAS
        (if (sign != 0) -sample else sample).toShort()
    }

    fun encodeSample(pcmVal: Short): Byte {
        var sample = pcmVal.toInt()
        val sign = if (sample < 0) {
            sample = -sample
            0x80
        } else {
            0x00
        }
        sample = min(sample, CLIP) + BIAS

        var exponent = 7
        var expMask = 0x4000
        while (exponent > 0 && (sample and expMask) == 0) {
            exponent--
            expMask = expMask shr 1
        }
        val mantissa = (sample shr (exponent + 3)) and 0x0F
        val ulawByte = (sign or (exponent shl 4) or mantissa).inv() and 0xFF
        return ulawByte.toByte()
    }

    fun encode(pcmShorts: ShortArray, length: Int = pcmShorts.size): ByteArray {
        val out = ByteArray(length)
        for (i in 0 until length) {
            out[i] = encodeSample(pcmShorts[i])
        }
        return out
    }

    fun decodeToShorts(mulawBytes: ByteArray, length: Int = mulawBytes.size): ShortArray {
        val out = ShortArray(length)
        for (i in 0 until length) {
            out[i] = decodeTable[mulawBytes[i].toInt() and 0xFF]
        }
        return out
    }
}
