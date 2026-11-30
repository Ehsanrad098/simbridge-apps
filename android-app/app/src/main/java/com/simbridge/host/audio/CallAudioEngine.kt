package com.simbridge.host.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.util.Base64
import com.simbridge.host.service.BridgeEventBus
import com.simbridge.host.telephony.ContactsAndHistoryHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Full-duplex 8000 Hz G.711 μ-law voice bridge using official Android 8+ SDK APIs:
 * - Tries VOICE_RECOGNITION / VOICE_COMMUNICATION AudioRecord sources
 * - Enables hardware DSP AcousticEchoCanceler, NoiseSuppressor, and AutomaticGainControl
 * - Plays incoming μ-law voice frames from iPhone via USAGE_VOICE_COMMUNICATION AudioTrack
 * - Emits outbound 20ms μ-law frames (160 bytes) to both BLE L2CAP and Wi-Fi WebSocket
 */
object CallAudioEngine {
    const val SAMPLE_RATE = 8000
    const val FRAME_SAMPLES = 160 // 20ms at 8 kHz = 160 bytes μ-law

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    var isStreaming: Boolean = false
        private set

    private var captureJob: Job? = null
    private var playbackTrack: AudioTrack? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var gainControl: AutomaticGainControl? = null

    var onOutboundMuLawFrame: ((ByteArray) -> Unit)? = null

    @SuppressLint("MissingPermission")
    fun start(context: Context): Boolean {
        if (isStreaming) return true
        if (!ContactsAndHistoryHelper.hasPermission(context, Manifest.permission.RECORD_AUDIO)) {
            BridgeEventBus.addLog("مجوز میکروفون برای انتقال دوطرفه صدا لازم است")
            return false
        }

        val minInBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(FRAME_SAMPLES * 4)

        val minOutBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(FRAME_SAMPLES * 4)

        val recorder = openBestAudioRecord(minInBuf * 2) ?: run {
            BridgeEventBus.addLog("خطا در راه‌اندازی ورودی صوتی تماس")
            return false
        }

        attachHardwareDsp(recorder.audioSessionId)

        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minOutBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (_: Exception) {
            null
        }

        try {
            track?.play()
        } catch (_: Exception) {
        }
        playbackTrack = track
        isStreaming = true

        captureJob = scope.launch {
            try {
                recorder.startRecording()
                val pcmBuf = ShortArray(FRAME_SAMPLES)
                while (isActive && isStreaming) {
                    val read = recorder.read(pcmBuf, 0, pcmBuf.size)
                    if (read > 0) {
                        val ulaw = MuLawCodec.encode(pcmBuf, read)
                        // Send over BLE L2CAP if active, plus emit WebSocket event
                        onOutboundMuLawFrame?.invoke(ulaw)
                        val b64 = Base64.encodeToString(ulaw, Base64.NO_WRAP)
                        BridgeEventBus.emitToClients(
                            JSONObject()
                                .put("type", "audio_mulaw")
                                .put("sampleRate", SAMPLE_RATE)
                                .put("b64", b64)
                        )
                    }
                }
            } catch (_: Exception) {
            } finally {
                try {
                    recorder.stop()
                    recorder.release()
                } catch (_: Exception) {
                }
            }
        }

        BridgeEventBus.addLog("پل صوتی دوطرفه (8kHz μ-law + حذف اکو سخت‌افزاری) فعال شد")
        return true
    }

    fun writeInboundMuLawFrame(mulawBytes: ByteArray) {
        if (!isStreaming || mulawBytes.isEmpty()) return
        val track = playbackTrack ?: return
        val pcmShorts = MuLawCodec.decodeToShorts(mulawBytes)
        try {
            track.write(pcmShorts, 0, pcmShorts.size)
        } catch (_: Exception) {
        }
    }

    fun writeInboundMuLawBase64(b64: String) {
        if (!isStreaming || b64.isEmpty()) return
        try {
            val raw = Base64.decode(b64, Base64.DEFAULT)
            writeInboundMuLawFrame(raw)
        } catch (_: Exception) {
        }
    }

    fun stop() {
        isStreaming = false
        captureJob?.cancel()
        captureJob = null
        releaseHardwareDsp()
        try {
            playbackTrack?.stop()
            playbackTrack?.release()
        } catch (_: Exception) {
        }
        playbackTrack = null
    }

    @SuppressLint("MissingPermission")
    private fun openBestAudioRecord(bufferBytes: Int): AudioRecord? {
        // On Android 8-9 try VOICE_RECOGNITION first; on Android 10+ VOICE_COMMUNICATION activates hardware AEC
        val sources = if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            intArrayOf(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                MediaRecorder.AudioSource.MIC
            )
        } else {
            intArrayOf(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC
            )
        }

        for (src in sources) {
            try {
                val rec = AudioRecord(
                    src,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferBytes
                )
                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    return rec
                }
                rec.release()
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun attachHardwareDsp(sessionId: Int) {
        releaseHardwareDsp()
        try {
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
            }
        } catch (_: Exception) {
        }
        try {
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(sessionId)?.apply { enabled = true }
            }
        } catch (_: Exception) {
        }
        try {
            if (AutomaticGainControl.isAvailable()) {
                gainControl = AutomaticGainControl.create(sessionId)?.apply { enabled = true }
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseHardwareDsp() {
        try { echoCanceler?.release() } catch (_: Exception) {}
        try { noiseSuppressor?.release() } catch (_: Exception) {}
        try { gainControl?.release() } catch (_: Exception) {}
        echoCanceler = null
        noiseSuppressor = null
        gainControl = null
    }
}
