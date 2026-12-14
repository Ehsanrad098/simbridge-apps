package com.simbridge.host.telephony

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import com.simbridge.host.audio.CallAudioEngine
import com.simbridge.host.service.BridgeEventBus
import org.json.JSONObject
import java.util.UUID

object CallController {

    @Volatile
    private var currentCallId: String = UUID.randomUUID().toString()

    @Volatile
    private var currentState: String = "idle"

    @Volatile
    private var currentNumber: String? = null

    @Volatile
    private var currentContactName: String? = null

    @Volatile
    private var speakerEnabled: Boolean = false

    @Volatile
    private var micMuted: Boolean = false

    @Volatile
    private var callOnHold: Boolean = false

    @Volatile
    private var answeredRemotely: Boolean = false

    fun getCurrentStateJson(): JSONObject {
        return JSONObject()
            .put("type", "call_state")
            .put("callId", currentCallId)
            .put("state", currentState)
            .put("number", currentNumber ?: JSONObject.NULL)
            .put("contactName", currentContactName ?: JSONObject.NULL)
            .put("simSlot", 0)
            .put("speaker", speakerEnabled)
            .put("muted", micMuted)
            .put("hold", callOnHold)
            .put("audioStream", CallAudioEngine.isStreaming)
    }

    /**
     * Instant Caller ID callback from Android 10+ CallScreeningService (no default dialer replacement needed).
     */
    fun onScreenedIncomingCall(context: Context, number: String) {
        currentNumber = number
        currentContactName = ContactsAndHistoryHelper.resolveContactName(context, number)
        if (currentState == "ringing") {
            BridgeEventBus.emitToClients(getCurrentStateJson())
        }
    }

    /**
     * Native Telecom InCallService state updates (Android 8+).
     */
    fun onTelecomCallUpdated(context: Context, call: Call, telecomState: Int) {
        val number = call.details?.handle?.schemeSpecificPart
        if (!number.isNullOrBlank()) {
            currentNumber = number
            currentContactName = ContactsAndHistoryHelper.resolveContactName(context, number)
        }

        val mapped = when (telecomState) {
            Call.STATE_RINGING -> "ringing"
            Call.STATE_DIALING, Call.STATE_CONNECTING -> "dialing"
            Call.STATE_ACTIVE -> "active"
            Call.STATE_HOLDING -> {
                callOnHold = true
                "active"
            }
            Call.STATE_DISCONNECTED, Call.STATE_DISCONNECTING -> "idle"
            else -> currentState
        }

        if (telecomState != Call.STATE_HOLDING) {
            callOnHold = false
        }

        applyStateTransition(context, mapped)
    }

    fun onTelecomCallRemoved(context: Context, call: Call) {
        if (SimBridgeInCallService.activeTelecomCall == null) {
            applyStateTransition(context, "idle")
        }
    }

    fun onTelecomAudioStateChanged(audioState: CallAudioState) {
        speakerEnabled = audioState.route == CallAudioState.ROUTE_SPEAKER
        micMuted = audioState.isMuted
        BridgeEventBus.emitToClients(getCurrentStateJson())
    }

    fun onBroadcastCallStateChanged(context: Context, extraState: String, incomingNumber: String?) {
        if (!incomingNumber.isNullOrBlank()) {
            currentNumber = incomingNumber
            currentContactName = ContactsAndHistoryHelper.resolveContactName(context, incomingNumber)
        }

        val mapped = when (extraState) {
            TelephonyManager.EXTRA_STATE_RINGING -> "ringing"
            TelephonyManager.EXTRA_STATE_OFFHOOK -> "active"
            TelephonyManager.EXTRA_STATE_IDLE -> "idle"
            else -> "idle"
        }
        applyStateTransition(context, mapped)
    }

    private fun applyStateTransition(context: Context, newState: String) {
        if (newState == "ringing" && currentState != "ringing") {
            currentCallId = UUID.randomUUID().toString()
            answeredRemotely = false
        }

        val previous = currentState
        currentState = newState

        if (newState == "active" && previous != "active") {
            val hasConnectedClient = BridgeEventBus.uiState.value.let { it.wifiClients > 0 || it.bleClients > 0 }
            if (answeredRemotely || hasConnectedClient) {
                // Re-apply speakerphone after Telecom audio routing settles (0ms, 550ms, 1500ms)
                // and start two-way μ-law audio bridge automatically
                setSpeakerphone(context, true)
                CallAudioEngine.start(context)
                val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
                mainHandler.postDelayed({
                    if (currentState == "active") setSpeakerphone(context, true)
                }, 550L)
                mainHandler.postDelayed({
                    if (currentState == "active") setSpeakerphone(context, true)
                }, 1500L)
            }
        }

        if (newState == "idle") {
            CallAudioEngine.stop()
            speakerEnabled = false
            micMuted = false
            callOnHold = false
            answeredRemotely = false

            if (previous != "idle") {
                val endedEvent = JSONObject()
                    .put("type", "call_state")
                    .put("callId", currentCallId)
                    .put("state", "ended")
                    .put("number", currentNumber ?: JSONObject.NULL)
                    .put("contactName", currentContactName ?: JSONObject.NULL)
                    .put("simSlot", 0)
                    .put("speaker", false)
                    .put("muted", false)
                    .put("hold", false)
                    .put("audioStream", false)
                BridgeEventBus.emitToClients(endedEvent)
            }
            currentNumber = null
            currentContactName = null
        }

        BridgeEventBus.updateUi {
            it.copy(callState = currentState, activeNumber = currentNumber)
        }
        if (previous != newState) {
            BridgeEventBus.addLog("وضعیت تماس: $currentState ${currentNumber ?: ""}".trim())
        }
        BridgeEventBus.emitToClients(getCurrentStateJson())
    }

    @SuppressLint("MissingPermission")
    fun answerIncomingCall(context: Context): Boolean {
        answeredRemotely = true
        if (SimBridgeInCallService.answerViaInCall()) {
            BridgeEventBus.addLog("پاسخ تماس از طریق InCallService انجام شد")
            return true
        }
        var ok = false
        if (ContactsAndHistoryHelper.hasPermission(context, Manifest.permission.ANSWER_PHONE_CALLS)) {
            try {
                val telecom = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
                @Suppress("DEPRECATION")
                telecom.acceptRingingCall()
                ok = true
                BridgeEventBus.addLog("تماس ورودی از راه دور پاسخ داده شد")
            } catch (e: Exception) {
                BridgeEventBus.addLog("خطا در acceptRingingCall: ${e.message}")
            }
        } else {
            BridgeEventBus.addLog("خطا: مجوز ANSWER_PHONE_CALLS داده نشده است")
        }

        // OEM fallback (Xiaomi/Samsung): simulate headset hook key press to accept ringing call
        if (!ok) {
            try {
                val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                am.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_HEADSETHOOK))
                am.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_HEADSETHOOK))
                ok = true
                BridgeEventBus.addLog("تلاش پاسخ تماس با کلید هندزفری")
            } catch (_: Exception) {
            }
        }
        return ok
    }

    @SuppressLint("MissingPermission")
    fun endOrRejectCall(context: Context): Boolean {
        CallAudioEngine.stop()
        if (SimBridgeInCallService.disconnectViaInCall()) {
            BridgeEventBus.addLog("قطع تماس از طریق InCallService انجام شد")
            return true
        }
        if (!ContactsAndHistoryHelper.hasPermission(context, Manifest.permission.ANSWER_PHONE_CALLS)) {
            BridgeEventBus.addLog("خطا: مجوز ANSWER_PHONE_CALLS برای قطع تماس لازم است")
            return false
        }
        return try {
            val telecom = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                @Suppress("DEPRECATION")
                telecom.endCall()
            } else {
                false
            }
            BridgeEventBus.addLog("درخواست قطع/رد تماس انجام شد ($ok)")
            // Also verify actual telephony state 700ms later so iPhone never stays stuck if call already ended
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                syncActualTelephonyState(context)
            }, 700L)
            ok
        } catch (e: Exception) {
            BridgeEventBus.addLog("خطا در قطع تماس: ${e.message}")
            syncActualTelephonyState(context)
            false
        }
    }

    @SuppressLint("MissingPermission")
    fun syncActualTelephonyState(context: Context) {
        try {
            val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return
            @Suppress("DEPRECATION")
            val state = tm.callState
            if (state == TelephonyManager.CALL_STATE_IDLE && currentState != "idle") {
                applyStateTransition(context, "idle")
            } else if (state == TelephonyManager.CALL_STATE_RINGING && currentState == "idle") {
                applyStateTransition(context, "ringing")
            } else if (state == TelephonyManager.CALL_STATE_OFFHOOK && currentState != "active") {
                applyStateTransition(context, "active")
            }
        } catch (_: Exception) {
        }
    }

    @SuppressLint("MissingPermission")
    fun placeOutgoingCall(context: Context, number: String, simSlot: Int = 0): Boolean {
        if (!ContactsAndHistoryHelper.hasPermission(context, Manifest.permission.CALL_PHONE)) {
            BridgeEventBus.addLog("خطا: مجوز CALL_PHONE داده نشده است")
            return false
        }
        val clean = number.filter { it.isDigit() || it in setOf('+', '*', '#') }.trim()
        if (clean.isEmpty()) return false

        return try {
            answeredRemotely = true
            currentCallId = UUID.randomUUID().toString()
            currentNumber = clean
            currentContactName = ContactsAndHistoryHelper.resolveContactName(context, clean)
            currentState = "dialing"

            val telecom = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            val uri = Uri.fromParts("tel", clean, null)
            val extras = Bundle()

            if (ContactsAndHistoryHelper.hasPermission(context, Manifest.permission.READ_PHONE_STATE)) {
                val accounts = telecom.callCapablePhoneAccounts
                if (accounts.size > 1 && simSlot in accounts.indices) {
                    extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, accounts[simSlot])
                } else if (accounts.size == 1) {
                    extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, accounts[0])
                }
            }

            var launched = false
            try {
                telecom.placeCall(uri, extras)
                launched = true
            } catch (e: Exception) {
                BridgeEventBus.addLog("placeCall ناموفق (${e.message}) — تلاش با ACTION_CALL")
            }

            if (!launched) {
                val callIntent = Intent(Intent.ACTION_CALL, uri).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(callIntent)
                launched = true
            }

            BridgeEventBus.addLog("شماره‌گیری $clean با سیم‌کارت ${simSlot + 1}")
            BridgeEventBus.emitToClients(getCurrentStateJson())

            // Safety check: if Android blocked background call launch, reset dialing state after 4s
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                if (currentState == "dialing") {
                    syncActualTelephonyState(context)
                    if (currentState == "dialing") {
                        BridgeEventBus.addLog("شماره‌گیری در پس‌زمینه توسط سیستم‌عامل مسدود شد (پنجره بازشو در پس‌زمینه را فعال کنید)")
                        applyStateTransition(context, "idle")
                    }
                }
            }, 4000L)

            launched
        } catch (e: Exception) {
            BridgeEventBus.addLog("خطا در شماره‌گیری: ${e.message}")
            applyStateTransition(context, "idle")
            false
        }
    }

    fun setSpeakerphone(context: Context, enabled: Boolean) {
        SimBridgeInCallService.setRouteSpeaker(enabled)
        try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (enabled) {
                    val speaker = audioManager.availableCommunicationDevices
                        .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    if (speaker != null) {
                        audioManager.setCommunicationDevice(speaker)
                    }
                } else {
                    audioManager.clearCommunicationDevice()
                }
            }
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = enabled
            speakerEnabled = enabled
            BridgeEventBus.addLog("بلندگو اندروید: ${if (enabled) "روشن" else "خاموش"}")
            BridgeEventBus.emitToClients(getCurrentStateJson())
        } catch (e: Exception) {
            BridgeEventBus.addLog("خطا در تغییر اسپیکر: ${e.message}")
        }
    }

    fun setMicMute(context: Context, muted: Boolean) {
        try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioManager.isMicrophoneMute = muted
            micMuted = muted
            BridgeEventBus.emitToClients(getCurrentStateJson())
        } catch (e: Exception) {
            BridgeEventBus.addLog("خطا در تغییر بی‌صدا: ${e.message}")
        }
    }

    fun setHold(enabled: Boolean) {
        if (SimBridgeInCallService.setHoldViaInCall(enabled)) {
            callOnHold = enabled
            BridgeEventBus.emitToClients(getCurrentStateJson())
        }
    }

    fun sendDtmf(digitStr: String) {
        val ch = digitStr.firstOrNull() ?: return
        SimBridgeInCallService.sendDtmfDigit(ch)
    }

    fun toggleAudioBridge(context: Context, enabled: Boolean) {
        if (enabled) {
            setSpeakerphone(context, true)
            CallAudioEngine.start(context)
        } else {
            CallAudioEngine.stop()
        }
        BridgeEventBus.emitToClients(getCurrentStateJson())
    }
}
