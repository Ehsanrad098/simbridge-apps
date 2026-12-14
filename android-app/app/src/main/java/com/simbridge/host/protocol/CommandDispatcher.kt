package com.simbridge.host.protocol

import android.content.Context
import android.os.BatteryManager
import android.os.Build
import com.simbridge.host.audio.CallAudioEngine
import com.simbridge.host.telephony.CallController
import com.simbridge.host.telephony.ContactsAndHistoryHelper
import com.simbridge.host.telephony.SmsController
import org.json.JSONObject

object CommandDispatcher {

    fun buildDeviceStatusJson(context: Context, eventType: String = "status"): JSONObject {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val battery = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.coerceIn(0, 100) ?: 100
        val charging = bm?.isCharging ?: false
        val sims = ContactsAndHistoryHelper.getActiveSims(context)
        val callJson = CallController.getCurrentStateJson()

        return JSONObject()
            .put("type", eventType)
            .put("ok", true)
            .put("deviceName", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
            .put("battery", battery)
            .put("charging", charging)
            .put("callState", callJson.optString("state", "idle"))
            .put("activeCall", callJson)
            .put("sims", ContactsAndHistoryHelper.simsToJson(sims))
    }

    /**
     * Processes an incoming JSON message from either Wi-Fi WebSocket or BLE GATT.
     * @return Optional immediate JSONObject reply to send back to the caller.
     */
    fun handleClientMessage(
        context: Context,
        msg: JSONObject,
        expectedPin: String,
        isAuthenticated: Boolean,
        isBleTransport: Boolean,
        onAuthenticated: () -> Unit
    ): JSONObject? {
        val type = msg.optString("type", "")

        if (type == "auth") {
            val suppliedPin = OtpExtractor.normalizeDigits(msg.optString("pin", "").trim())
            return if (suppliedPin == expectedPin) {
                onAuthenticated()
                buildDeviceStatusJson(context, eventType = "auth_result")
            } else {
                JSONObject()
                    .put("type", "auth_result")
                    .put("ok", false)
                    .put("error", "پین واردشده نادرست است")
            }
        }

        if (!isAuthenticated) {
            return JSONObject()
                .put("type", "error")
                .put("error", "ابتدا احراز هویت با پین (auth) انجام شود")
        }

        return when (type) {
            "ping" -> buildDeviceStatusJson(context, eventType = "status")

            "call_action" -> {
                when (msg.optString("action")) {
                    "answer" -> CallController.answerIncomingCall(context)
                    "hangup" -> CallController.endOrRejectCall(context)
                    "speaker" -> CallController.setSpeakerphone(context, msg.optBoolean("enabled", true))
                    "mute" -> CallController.setMicMute(context, msg.optBoolean("enabled", true))
                    "hold" -> CallController.setHold(msg.optBoolean("enabled", true))
                    "dtmf" -> CallController.sendDtmf(msg.optString("digit", ""))
                    "audio_stream" -> CallController.toggleAudioBridge(context, msg.optBoolean("enabled", true))
                }
                CallController.getCurrentStateJson()
            }

            "dial" -> {
                val number = OtpExtractor.normalizeDigits(msg.optString("number", ""))
                val simSlot = msg.optInt("simSlot", 0)
                val ok = CallController.placeOutgoingCall(context, number, simSlot)
                JSONObject()
                    .put("type", "dial_result")
                    .put("ok", ok)
                    .put("number", number)
            }

            "sms_send" -> {
                val address = OtpExtractor.normalizeDigits(msg.optString("address", ""))
                val body = msg.optString("body", "")
                val simSlot = msg.optInt("simSlot", 0)
                val tempId = msg.optString("tempId", "")
                val sendRes = SmsController.sendSms(context, address, body, simSlot)

                JSONObject()
                    .put("type", "sms_sent")
                    .put("tempId", tempId)
                    .put("ok", sendRes.isSuccess)
                    .put("address", address)
                    .put("timestamp", System.currentTimeMillis())
                    .put("error", sendRes.exceptionOrNull()?.message ?: JSONObject.NULL)
            }

            "sync_request" -> {
                val limit = if (isBleTransport) 8 else msg.optInt("limit", 50).coerceIn(5, 100)
                val contactMap = ContactsAndHistoryHelper.buildContactNameMap(context)
                val response = JSONObject()
                    .put("type", "sync_data")
                    .put("threads", ContactsAndHistoryHelper.readSmsThreadsJson(context, limit, contactMap))
                    .put("callLogs", ContactsAndHistoryHelper.readCallLogsJson(context, if (isBleTransport) 8 else 40, contactMap))
                if (!isBleTransport && msg.optBoolean("includeContacts", true)) {
                    response.put("contacts", ContactsAndHistoryHelper.readContactsJson(context, 250))
                }
                response
            }

            "thread_request" -> {
                val threadId = msg.optString("threadId", "")
                val address = msg.optString("address", "")
                val limit = if (isBleTransport) 15 else 80
                JSONObject()
                    .put("type", "thread_messages")
                    .put("threadId", threadId)
                    .put("address", address)
                    .put("messages", ContactsAndHistoryHelper.readThreadMessagesJson(context, threadId, address, limit))
            }

            "audio_test" -> {
                val enabled = msg.optBoolean("enabled", true)
                if (enabled) {
                    CallAudioEngine.sendTestTone(context)
                } else if (CallController.getCurrentStateJson().optString("state") == "idle") {
                    CallAudioEngine.stop()
                }
                JSONObject()
                    .put("type", "audio_test_result")
                    .put("ok", CallAudioEngine.isStreaming)
                    .put("streaming", CallAudioEngine.isStreaming)
            }

            "audio_mulaw" -> {
                if (!isBleTransport) {
                    val b64 = msg.optString("b64", "")
                    if (b64.isNotEmpty()) {
                        CallAudioEngine.writeInboundMuLawBase64(b64)
                    }
                }
                null
            }

            else -> null
        }
    }
}
