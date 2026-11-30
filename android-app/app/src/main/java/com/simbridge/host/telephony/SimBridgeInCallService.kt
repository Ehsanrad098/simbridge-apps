package com.simbridge.host.telephony

import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.InCallService
import android.telecom.VideoProfile
import com.simbridge.host.service.BridgeEventBus

/**
 * Native Android 8+ InCallService.
 * Works either when paired via CompanionDeviceManager (MANAGE_ONGOING_CALLS)
 * or when SimBridge is granted Default Phone / Call Companion role.
 * Unlocks native DTMF tone generation, Call Hold/Unhold, Audio Route control, and instant Caller ID.
 */
class SimBridgeInCallService : InCallService() {

    private val callCallback = object : Call.Callback() {
        override fun onStateChanged(call: Call, state: Int) {
            CallController.onTelecomCallUpdated(applicationContext, call, state)
        }
    }

    override fun onBind(intent: android.content.Intent?): android.os.IBinder? {
        instance = this
        return super.onBind(intent)
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onCallAdded(call: Call) {
        super.onCallAdded(call)
        activeTelecomCall = call
        call.registerCallback(callCallback)
        val state = call.details?.state ?: call.state
        CallController.onTelecomCallUpdated(applicationContext, call, state)
    }

    override fun onCallRemoved(call: Call) {
        call.unregisterCallback(callCallback)
        if (activeTelecomCall == call) {
            activeTelecomCall = null
        }
        CallController.onTelecomCallRemoved(applicationContext, call)
        super.onCallRemoved(call)
    }

    override fun onCallAudioStateChanged(audioState: CallAudioState?) {
        super.onCallAudioStateChanged(audioState)
        if (audioState != null) {
            CallController.onTelecomAudioStateChanged(audioState)
        }
    }

    companion object {
        @Volatile
        var instance: SimBridgeInCallService? = null
            private set

        @Volatile
        var activeTelecomCall: Call? = null
            private set

        fun answerViaInCall(): Boolean {
            val call = activeTelecomCall ?: return false
            return try {
                call.answer(VideoProfile.STATE_AUDIO_ONLY)
                true
            } catch (_: Exception) {
                false
            }
        }

        fun disconnectViaInCall(): Boolean {
            val call = activeTelecomCall ?: return false
            return try {
                call.disconnect()
                true
            } catch (_: Exception) {
                false
            }
        }

        fun setHoldViaInCall(hold: Boolean): Boolean {
            val call = activeTelecomCall ?: return false
            return try {
                if (hold) call.hold() else call.unhold()
                true
            } catch (_: Exception) {
                false
            }
        }

        fun sendDtmfDigit(digit: Char): Boolean {
            val call = activeTelecomCall ?: return false
            return try {
                call.playDtmfTone(digit)
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    try { call.stopDtmfTone() } catch (_: Exception) {}
                }, 180L)
                BridgeEventBus.addLog("ارسال کلید DTMF '$digit' روی خط مکالمه")
                true
            } catch (_: Exception) {
                false
            }
        }

        fun setRouteSpeaker(enabled: Boolean): Boolean {
            val svc = instance ?: return false
            return try {
                svc.setAudioRoute(
                    if (enabled) CallAudioState.ROUTE_SPEAKER else CallAudioState.ROUTE_WIRED_OR_EARPIECE
                )
                true
            } catch (_: Exception) {
                false
            }
        }
    }
}
