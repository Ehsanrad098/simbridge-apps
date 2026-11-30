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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Full-duplex 8000 Hz G.711 μ-law voice bridge for unrooted Android 8+:
 * - Uses VOICE_RECOGNITION / MIC AudioRecord (which captures loudspeaker cleanly even during MODE_IN_CALL)
 *   with hardware AcousticEchoCanceler + NoiseSuppressor + AutomaticGainControl
 * - Plays incoming iPhone voice via USAGE_MEDIA AudioTrack so Android's call HAL does not mute it
 *   while cellular MODE_IN_CALL owns USAGE_VOICE_COMMUNICATION
 * - Streams 20ms μ-law frames in strict order over both BLE L2CAP and Wi-Fi WebSocket
 */
object CallAudioEngine {
    const val SAMPLE_RATE = 8000
    const val FRAME_SAMPLES = 320 // 40ms at 8 kHz = 320 bytes μ-law (25 fps -> low WebSocket overhead)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    var isStreaming: Boolean = false
        private set

    private var captureJob: Job? = null
    private var playbackTrack: AudioTrack? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var gainControl: AutomaticGainControl? = null
    private var savedMediaVolume: Int? = null
    private var appContextRef: Context? = null

    var onOutboundMuLawFrame: ((ByteArray) -> Unit)? = null

    @SuppressLint("MissingPermission")
    fun start(context: Context): Boolean {
        if (isStreaming) return true
        appContextRef = context.applicationContext

        if (!ContactsAndHistoryHelper.hasPermission(context, Manifest.permission.RECORD_AUDIO)) {
            BridgeEventBus.addLog("مجوز میکروفون (RECORD_AUDIO) داده نشده است")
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
            BridgeEventBus.addLog("خطا در باز کردن ورودی صدا برای مکالمه")
            return false
        }

        attachHardwareDsp(recorder.audioSessionId)
        boostMediaVolumeForCall(context)

        val track = createPlaybackTrack(minOutBuf * 2)
        try {
            track?.play()
        } catch (_: Exception) {
        }
        playbackTrack = track
        isStreaming = true
        BridgeEventBus.updateUi { it.copy(audioActive = true) }

        captureJob = scope.launch {
            var sentFrames = 0L
            try {
                recorder.startRecording()
                val pcmBuf = ShortArray(FRAME_SAMPLES)
                while (isActive && isStreaming) {
                    val read = recorder.read(pcmBuf, 0, pcmBuf.size)
                    if (read > 0) {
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
                            BridgeEventBus.addLog("اولین بسته صدای مکالمه به آیفون ارسال شد")
                        }
                    }
                }
            } catch (e: Exception) {
                BridgeEventBus.addLog("خطا در استریم صدا: ${e.message}")
            } finally {
                try {
                    recorder.stop()
                    recorder.release()
                } catch (_: Exception) {
                }
            }
        }

        BridgeEventBus.addLog("انتقال صدای دوطرفه مکالمه فعال شد (8kHz μ-law)")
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
        // Try USAGE_MEDIA first so Android's GSM call HAL does not silence secondary voice tracks,
        // falling back to USAGE_VOICE_COMMUNICATION if needed.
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
    private fun openBestAudioRecord(bufferBytes: Int): AudioRecord? {
        // VOICE_RECOGNITION & MIC avoid MODE_IN_CALL hardware mute on Samsung/Xiaomi Android 10-14
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION
        )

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
                    BridgeEventBus.addLog("ساخت AudioRecord با منبع $src")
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
