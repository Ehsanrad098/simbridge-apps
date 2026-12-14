package com.simbridge.host.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.util.Base64
import com.simbridge.host.service.BridgeEventBus
import com.simbridge.host.telephony.ContactsAndHistoryHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.sin

/**
 * Full-duplex 8000 Hz G.711 μ-law voice bridge for unrooted Android 8+:
 * - Non-blocking bounded playback queue so WebSocket/L2CAP never stalls on AudioTrack.write()
 * - Probes AudioRecord sources (VOICE_RECOGNITION -> MIC -> VOICE_COMMUNICATION -> CAMCORDER)
 *   and switches automatically if the device HAL zeroes out a source during MODE_IN_CALL
 * - Supports standalone two-way Audio Test / Loopback mode (no cellular call required)
 */
object CallAudioEngine {
    const val SAMPLE_RATE = 8000
    const val FRAME_SAMPLES = 320 // 40ms at 8 kHz = 320 bytes μ-law

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    var isStreaming: Boolean = false
        private set

    private var captureJob: Job? = null
    private var playbackJob: Job? = null
    private var playbackTrack: AudioTrack? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var gainControl: AutomaticGainControl? = null
    private var savedMediaVolume: Int? = null
    private var appContextRef: Context? = null

    private val inboundAudioQueue = Channel<ByteArray>(
        capacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    var onOutboundMuLawFrame: ((ByteArray) -> Unit)? = null

    @SuppressLint("MissingPermission")
    fun start(context: Context): Boolean {
        if (isStreaming) return true
        appContextRef = context.applicationContext

        if (!ContactsAndHistoryHelper.hasPermission(context, Manifest.permission.RECORD_AUDIO)) {
            BridgeEventBus.addLog("خطا: مجوز میکروفون (RECORD_AUDIO) داده نشده است")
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

        val candidateSources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.CAMCORDER
        )

        var activeSourceIdx = 0
        var candidateRec = openAudioRecord(candidateSources[activeSourceIdx], minInBuf * 2)
        while (candidateRec == null && activeSourceIdx + 1 < candidateSources.size) {
            activeSourceIdx++
            candidateRec = openAudioRecord(candidateSources[activeSourceIdx], minInBuf * 2)
        }
        val initialRecorder = candidateRec ?: run {
            BridgeEventBus.addLog("خطا: هیچ ورودی میکروفونی باز نشد")
            return false
        }

        attachHardwareDsp(initialRecorder.audioSessionId)
        boostMediaVolumeForCall(context)

        val track = createPlaybackTrack(minOutBuf * 2)
        try {
            track?.play()
        } catch (_: Exception) {
        }
        playbackTrack = track
        isStreaming = true
        BridgeEventBus.updateUi { it.copy(audioActive = true) }

        // Drain inbound queue on a dedicated coroutine so WebSocket/L2CAP threads never block
        while (inboundAudioQueue.tryReceive().isSuccess) {
            // Clear stale frames from any previous session
        }
        playbackJob = scope.launch {
            for (frame in inboundAudioQueue) {
                if (!isActive || !isStreaming) break
                val t = playbackTrack ?: continue
                val pcmShorts = MuLawCodec.decodeToShorts(frame)
                try {
                    t.write(pcmShorts, 0, pcmShorts.size)
                } catch (_: Exception) {
                }
            }
        }

        captureJob = scope.launch {
            var currentRec: AudioRecord = initialRecorder
            var sentFrames = 0L
            var consecutiveZeroFrames = 0
            try {
                currentRec.startRecording()
                val pcmBuf = ShortArray(FRAME_SAMPLES)
                while (isActive && isStreaming) {
                    val read = currentRec.read(pcmBuf, 0, pcmBuf.size)
                    if (read > 0) {
                        var peak = 0
                        for (i in 0 until read) {
                            val v = abs(pcmBuf[i].toInt())
                            if (v > peak) peak = v
                        }

                        if (peak == 0) {
                            consecutiveZeroFrames++
                            // If AudioFlinger zeroes this source for ~1.5s, probe next AudioSource automatically
                            if (consecutiveZeroFrames >= 38 && activeSourceIdx + 1 < candidateSources.size) {
                                consecutiveZeroFrames = 0
                                activeSourceIdx++
                                val nextSrc = candidateSources[activeSourceIdx]
                                val nextRec = openAudioRecord(nextSrc, minInBuf * 2)
                                if (nextRec != null) {
                                    BridgeEventBus.addLog("ورودی قبلی بی‌صدا بود؛ تغییر به منبع $nextSrc")
                                    try {
                                        currentRec.stop()
                                        currentRec.release()
                                    } catch (_: Exception) {
                                    }
                                    currentRec = nextRec
                                    attachHardwareDsp(currentRec.audioSessionId)
                                    currentRec.startRecording()
                                    continue
                                }
                            }
                        } else {
                            consecutiveZeroFrames = 0
                        }

                        val ulaw = MuLawCodec.encode(pcmBuf, read)
                        onOutboundMuLawFrame?.invoke(ulaw)
                        val b64 = Base64.encodeToString(ulaw, Base64.NO_WRAP)
                        BridgeEventBus.emitAudioToClients(
                            JSONObject()
                                .put("type", "audio_mulaw")
                                .put("sampleRate", SAMPLE_RATE)
                                .put("b64", b64)
                        )
                        sentFrames++
                        if (sentFrames == 1L) {
                            BridgeEventBus.addLog("اولین بسته صدا ارسال شد (سطح صدا: $peak)")
                        }
                    }
                }
            } catch (e: Exception) {
                BridgeEventBus.addLog("خطا در استریم صدا: ${e.message}")
            } finally {
                try {
                    currentRec.stop()
                    currentRec.release()
                } catch (_: Exception) {
                }
            }
        }

        BridgeEventBus.addLog("انتقال صدای دوطرفه مکالمه فعال شد (8kHz μ-law)")
        return true
    }

    /**
     * Generates a clean 1-second 660 Hz test tone toward iPhone + plays locally on Android
     * so the user can verify speaker & transport immediately without a cellular call.
     */
    fun sendTestTone(context: Context) {
        scope.launch {
            val wasStreaming = isStreaming
            if (!wasStreaming) {
                start(context)
            }
            val totalFrames = 25 // 1 second (25 * 40ms)
            val pcm = ShortArray(FRAME_SAMPLES)
            var sampleIdx = 0
            for (f in 0 until totalFrames) {
                for (i in 0 until FRAME_SAMPLES) {
                    val t = sampleIdx.toDouble() / SAMPLE_RATE.toDouble()
                    pcm[i] = (sin(2.0 * Math.PI * 660.0 * t) * 14000.0).toInt().toShort()
                    sampleIdx++
                }
                val ulaw = MuLawCodec.encode(pcm, FRAME_SAMPLES)
                onOutboundMuLawFrame?.invoke(ulaw)
                val b64 = Base64.encodeToString(ulaw, Base64.NO_WRAP)
                BridgeEventBus.emitAudioToClients(
                    JSONObject()
                        .put("type", "audio_mulaw")
                        .put("sampleRate", SAMPLE_RATE)
                        .put("b64", b64)
                )
                kotlinx.coroutines.delay(38L)
            }
            BridgeEventBus.addLog("بوق تست صدا (۱ ثانیه) به آیفون ارسال شد")
        }
    }

    fun writeInboundMuLawFrame(mulawBytes: ByteArray) {
        if (!isStreaming || mulawBytes.isEmpty()) return
        inboundAudioQueue.trySend(mulawBytes)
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
        playbackJob?.cancel()
        playbackJob = null
        while (inboundAudioQueue.tryReceive().isSuccess) {}
        releaseHardwareDsp()
        restoreMediaVolume()
        try {
            playbackTrack?.stop()
            playbackTrack?.release()
        } catch (_: Exception) {
        }
        playbackTrack = null
        BridgeEventBus.updateUi { it.copy(audioActive = false) }
    }

    private fun createPlaybackTrack(bufferBytes: Int): AudioTrack? {
        val usages = intArrayOf(
            AudioAttributes.USAGE_MEDIA,
            AudioAttributes.USAGE_VOICE_COMMUNICATION
        )
        for (usage in usages) {
            try {
                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(usage)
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
                    .setBufferSizeInBytes(bufferBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                    .build()
                if (track.state == AudioTrack.STATE_INITIALIZED) {
                    return track
                }
                track.release()
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun boostMediaVolumeForCall(context: Context) {
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            if (savedMediaVolume == null) {
                savedMediaVolume = cur
            }
            val target = (max * 0.85).toInt().coerceAtLeast(1)
            if (cur < target) {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
            }
        } catch (_: Exception) {
        }
    }

    private fun restoreMediaVolume() {
        val prev = savedMediaVolume ?: return
        savedMediaVolume = null
        try {
            val am = appContextRef?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            am.setStreamVolume(AudioManager.STREAM_MUSIC, prev, 0)
        } catch (_: Exception) {
        }
    }

    @SuppressLint("MissingPermission")
    private fun openAudioRecord(source: Int, bufferBytes: Int): AudioRecord? {
        return try {
            val rec = AudioRecord(
                source,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferBytes
            )
            if (rec.state == AudioRecord.STATE_INITIALIZED) {
                BridgeEventBus.addLog("ساخت AudioRecord با منبع $source")
                rec
            } else {
                rec.release()
                null
            }
        } catch (_: Exception) {
            null
        }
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
