package com.simbridge.host.telephony

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Telephony
import android.telephony.SubscriptionManager
import androidx.core.content.ContextCompat
import com.simbridge.host.protocol.OtpExtractor
import org.json.JSONArray
import org.json.JSONObject

data class SimCardInfo(
    val slot: Int,
    val subId: Int,
    val carrier: String
)

object ContactsAndHistoryHelper {

    fun hasPermission(context: Context, perm: String): Boolean {
        return ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
    }

    @SuppressLint("MissingPermission")
    fun getActiveSims(context: Context): List<SimCardInfo> {
        if (!hasPermission(context, Manifest.permission.READ_PHONE_STATE)) {
            return listOf(SimCardInfo(0, -1, "SIM 1"))
        }
        return try {
            val subManager = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
            val list = subManager?.activeSubscriptionInfoList.orEmpty()
            if (list.isEmpty()) {
                listOf(SimCardInfo(0, -1, "SIM 1"))
            } else {
                list.map { info ->
                    SimCardInfo(
                        slot = info.simSlotIndex.coerceAtLeast(0),
                        subId = info.subscriptionId,
                        carrier = info.carrierName?.toString()?.takeIf { it.isNotBlank() }
                            ?: info.displayName?.toString()
                            ?: "SIM ${info.simSlotIndex + 1}"
                    )
                }.sortedBy { it.slot }
            }
        } catch (_: Exception) {
            listOf(SimCardInfo(0, -1, "SIM 1"))
        }
    }

    fun simsToJson(sims: List<SimCardInfo>): JSONArray {
        val arr = JSONArray()
        for (sim in sims) {
            arr.put(
                JSONObject()
                    .put("slot", sim.slot)
                    .put("subId", sim.subId)
                    .put("carrier", sim.carrier)
            )
        }
        return arr
    }

    private fun normalizePhoneKey(number: String?): String {
        if (number.isNullOrBlank()) return ""
        val digits = OtpExtractor.normalizeDigits(number).filter { it.isDigit() }
        return if (digits.length > 9) digits.takeLast(9) else digits
    }

    /**
     * Loads contacts ONCE in a single fast SQLite scan (~15ms) instead of 100+ individual queries.
     */
    fun buildContactNameMap(context: Context): Map<String, String> {
        val map = HashMap<String, String>()
        if (!hasPermission(context, Manifest.permission.READ_CONTACTS)) return map
        try {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                ),
                null,
                null,
                null
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val name = cursor.getString(0)?.trim().orEmpty()
                    val num = cursor.getString(1)?.trim().orEmpty()
                    if (name.isEmpty() || num.isEmpty()) continue
                    val key = normalizePhoneKey(num)
                    if (key.isNotEmpty()) {
                        map.putIfAbsent(key, name)
                    }
                }
            }
        } catch (_: Exception) {
        }
        return map
    }

    fun resolveContactName(context: Context, phoneNumber: String?): String? {
        if (phoneNumber.isNullOrBlank()) return null
        if (!hasPermission(context, Manifest.permission.READ_CONTACTS)) return null
        return try {
            val uri = Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                Uri.encode(phoneNumber)
            )
            context.contentResolver.query(
                uri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun readSmsThreadsJson(
        context: Context,
        limit: Int = 50,
        contactMap: Map<String, String> = buildContactNameMap(context)
    ): JSONArray {
        val result = JSONArray()
        if (!hasPermission(context, Manifest.permission.READ_SMS)) return result

        val seenThreads = LinkedHashMap<String, JSONObject>()
        try {
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf(
                    Telephony.Sms._ID,
                    Telephony.Sms.THREAD_ID,
                    Telephony.Sms.ADDRESS,
                    Telephony.Sms.BODY,
                    Telephony.Sms.DATE,
                    Telephony.Sms.READ,
                    Telephony.Sms.TYPE
                ),
                null,
                null,
                "${Telephony.Sms.DATE} DESC"
            )?.use { cursor ->
                while (cursor.moveToNext() && seenThreads.size < limit) {
                    val threadId = cursor.getString(1) ?: ""
                    val address = cursor.getString(2) ?: "Unknown"
                    val key = if (threadId.isNotBlank()) threadId else address
                    if (seenThreads.containsKey(key)) continue

                    val body = cursor.getString(3) ?: ""
                    val date = cursor.getLong(4)
                    val read = cursor.getInt(5) == 1
                    val type = cursor.getInt(6)
                    val contactName = contactMap[normalizePhoneKey(address)]

                    val threadObj = JSONObject()
                        .put("threadId", threadId)
                        .put("address", address)
                        .put("contactName", contactName ?: JSONObject.NULL)
                        .put("lastBody", body)
                        .put("timestamp", date)
                        .put("unread", !read && type == Telephony.Sms.MESSAGE_TYPE_INBOX)
                        .put("otp", OtpExtractor.extractOtp(body) ?: JSONObject.NULL)

                    seenThreads[key] = threadObj
                }
            }
        } catch (_: Exception) {
        }

        for (item in seenThreads.values) {
            result.put(item)
        }
        return result
    }

    fun readThreadMessagesJson(
        context: Context,
        threadId: String?,
        address: String?,
        limit: Int = 80
    ): JSONArray {
        val messages = ArrayList<JSONObject>()
        if (!hasPermission(context, Manifest.permission.READ_SMS)) return JSONArray()

        val selection: String
        val selectionArgs: Array<String>
        if (!threadId.isNullOrBlank() && threadId != "0") {
            selection = "${Telephony.Sms.THREAD_ID} = ?"
            selectionArgs = arrayOf(threadId)
        } else if (!address.isNullOrBlank()) {
            selection = "${Telephony.Sms.ADDRESS} = ?"
            selectionArgs = arrayOf(address)
        } else {
            return JSONArray()
        }

        try {
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf(
                    Telephony.Sms._ID,
                    Telephony.Sms.ADDRESS,
                    Telephony.Sms.BODY,
                    Telephony.Sms.DATE,
                    Telephony.Sms.TYPE
                ),
                selection,
                selectionArgs,
                "${Telephony.Sms.DATE} DESC"
            )?.use { cursor ->
                while (cursor.moveToNext() && messages.size < limit) {
                    val id = cursor.getString(0) ?: ""
                    val msgAddr = cursor.getString(1) ?: (address ?: "")
                    val body = cursor.getString(2) ?: ""
                    val date = cursor.getLong(3)
                    val type = cursor.getInt(4)
                    val outgoing = type != Telephony.Sms.MESSAGE_TYPE_INBOX

                    messages.add(
                        JSONObject()
                            .put("id", id)
                            .put("address", msgAddr)
                            .put("body", body)
                            .put("timestamp", date)
                            .put("outgoing", outgoing)
                            .put("otp", OtpExtractor.extractOtp(body) ?: JSONObject.NULL)
                    )
                }
            }
        } catch (_: Exception) {
        }

        messages.reverse()
        val arr = JSONArray()
        for (m in messages) arr.put(m)
        return arr
    }

    fun readCallLogsJson(
        context: Context,
        limit: Int = 50,
        contactMap: Map<String, String> = buildContactNameMap(context)
    ): JSONArray {
        val arr = JSONArray()
        if (!hasPermission(context, Manifest.permission.READ_CALL_LOG)) return arr

        try {
            context.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(
                    CallLog.Calls._ID,
                    CallLog.Calls.NUMBER,
                    CallLog.Calls.CACHED_NAME,
                    CallLog.Calls.TYPE,
                    CallLog.Calls.DATE,
                    CallLog.Calls.DURATION
                ),
                null,
                null,
                "${CallLog.Calls.DATE} DESC"
            )?.use { cursor ->
                var count = 0
                while (cursor.moveToNext() && count < limit) {
                    val id = cursor.getString(0) ?: ""
                    val number = cursor.getString(1) ?: "Unknown"
                    val cachedName = cursor.getString(2)?.takeIf { it.isNotBlank() }
                        ?: contactMap[normalizePhoneKey(number)]
                    val rawType = cursor.getInt(3)
                    val date = cursor.getLong(4)
                    val duration = cursor.getLong(5)

                    val callType = when (rawType) {
                        CallLog.Calls.INCOMING_TYPE -> "incoming"
                        CallLog.Calls.OUTGOING_TYPE -> "outgoing"
                        CallLog.Calls.MISSED_TYPE -> "missed"
                        CallLog.Calls.REJECTED_TYPE -> "rejected"
                        else -> "other"
                    }

                    arr.put(
                        JSONObject()
                            .put("id", id)
                            .put("number", number)
                            .put("contactName", cachedName ?: JSONObject.NULL)
                            .put("callType", callType)
                            .put("timestamp", date)
                            .put("durationSec", duration)
                    )
                    count++
                }
            }
        } catch (_: Exception) {
        }
        return arr
    }

    fun readContactsJson(context: Context, limit: Int = 250): JSONArray {
        val arr = JSONArray()
        if (!hasPermission(context, Manifest.permission.READ_CONTACTS)) return arr

        val seen = HashSet<String>()
        try {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                ),
                null,
                null,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC"
            )?.use { cursor ->
                while (cursor.moveToNext() && arr.length() < limit) {
                    val name = cursor.getString(0)?.trim().orEmpty()
                    val number = cursor.getString(1)?.trim().orEmpty()
                    if (name.isEmpty() || number.isEmpty()) continue
                    val key = "$name|$number"
                    if (!seen.add(key)) continue

                    arr.put(
                        JSONObject()
                            .put("name", name)
                            .put("number", number)
                    )
                }
            }
        } catch (_: Exception) {
        }
        return arr
    }
}
