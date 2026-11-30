package com.simbridge.host.telephony

import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import com.simbridge.host.protocol.OtpExtractor
import com.simbridge.host.service.BridgeEventBus
import org.json.JSONObject

/**
 * Watches `content://sms` directly via ContentObserver.
 * Catches incoming SMS reliably on Samsung/Xiaomi/Android 10-16 even when
 * static SMS_RECEIVED broadcasts are delayed or blocked by OEM battery savers.
 */
class SmsContentObserver(private val context: Context) :
    ContentObserver(Handler(Looper.getMainLooper())) {

    private var lastSeenSmsId: Long = readLatestSmsId()
    private val emittedKeys = HashSet<String>()

    fun register() {
        try {
            context.contentResolver.registerContentObserver(
                Telephony.Sms.CONTENT_URI,
                true,
                this
            )
        } catch (_: Exception) {
        }
    }

    fun unregister() {
        try {
            context.contentResolver.unregisterContentObserver(this)
        } catch (_: Exception) {
        }
    }

    override fun onChange(selfChange: Boolean, uri: Uri?) {
        super.onChange(selfChange, uri)
        checkLatestInboxSms()
    }

    private fun readLatestSmsId(): Long {
        if (!ContactsAndHistoryHelper.hasPermission(context, android.Manifest.permission.READ_SMS)) {
            return 0L
        }
        return try {
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf(Telephony.Sms._ID),
                null,
                null,
                "${Telephony.Sms._ID} DESC LIMIT 1"
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getLong(0) else 0L
            } ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    private fun checkLatestInboxSms() {
        if (!ContactsAndHistoryHelper.hasPermission(context, android.Manifest.permission.READ_SMS)) return
        try {
            context.contentResolver.query(
                Telephony.Sms.Inbox.CONTENT_URI,
                arrayOf(
                    Telephony.Sms._ID,
                    Telephony.Sms.THREAD_ID,
                    Telephony.Sms.ADDRESS,
                    Telephony.Sms.BODY,
                    Telephony.Sms.DATE
                ),
                "${Telephony.Sms._ID} > ?",
                arrayOf(lastSeenSmsId.toString()),
                "${Telephony.Sms._ID} ASC"
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(0)
                    if (id > lastSeenSmsId) lastSeenSmsId = id
                    val threadId = cursor.getString(1) ?: ""
                    val sender = cursor.getString(2) ?: "Unknown"
                    val body = cursor.getString(3) ?: ""
                    val timestamp = cursor.getLong(4)

                    val dedupKey = "$sender|${timestamp / 3000L}|${body.take(24)}"
                    if (!emittedKeys.add(dedupKey)) continue
                    if (emittedKeys.size > 200) emittedKeys.clear()

                    val contactName = ContactsAndHistoryHelper.resolveContactName(context, sender)
                    val otp = OtpExtractor.extractOtp(body)

                    val event = JSONObject()
                        .put("type", "sms_incoming")
                        .put("id", id.toString())
                        .put("threadId", threadId)
                        .put("address", sender)
                        .put("contactName", contactName ?: JSONObject.NULL)
                        .put("body", body)
                        .put("timestamp", timestamp)
                        .put("simSlot", 0)
                        .put("otp", otp ?: JSONObject.NULL)

                    BridgeEventBus.addLog("پیامک دریافتی (Observer) از ${contactName ?: sender}")
                    BridgeEventBus.emitToClients(event)
                }
            }
        } catch (_: Exception) {
        }
    }
}
