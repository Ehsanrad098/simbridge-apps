package com.simbridge.host.telephony

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import com.simbridge.host.protocol.OtpExtractor
import com.simbridge.host.service.BridgeEventBus
import org.json.JSONObject
import java.util.UUID

class SmsBroadcastReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return

        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent)
        if (messages.isNullOrEmpty()) return

        // Group multipart SMS segments by originating address
        val groupedBody = LinkedHashMap<String, StringBuilder>()
        var timestamp = System.currentTimeMillis()
        for (sms in messages) {
            val sender = sms.displayOriginatingAddress ?: sms.originatingAddress ?: "Unknown"
            groupedBody.getOrPut(sender) { StringBuilder() }.append(sms.displayMessageBody ?: sms.messageBody ?: "")
            if (sms.timestampMillis > 0) timestamp = sms.timestampMillis
        }

        val slot = intent.getIntExtra("slot", intent.getIntExtra("phone", 0)).coerceAtLeast(0)

        for ((sender, bodyBuilder) in groupedBody) {
            val fullBody = bodyBuilder.toString()
            val contactName = ContactsAndHistoryHelper.resolveContactName(context, sender)
            val otp = OtpExtractor.extractOtp(fullBody)

            val event = JSONObject()
                .put("type", "sms_incoming")
                .put("id", UUID.randomUUID().toString())
                .put("threadId", "")
                .put("address", sender)
                .put("contactName", contactName ?: JSONObject.NULL)
                .put("body", fullBody)
                .put("timestamp", timestamp)
                .put("simSlot", slot)
                .put("otp", otp ?: JSONObject.NULL)

            BridgeEventBus.addLog("پیامک جدید از ${contactName ?: sender}${if (otp != null) " (رمز: $otp)" else ""}")
            BridgeEventBus.emitToClients(event)
        }
    }
}
