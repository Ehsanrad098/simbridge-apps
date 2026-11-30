package com.simbridge.host.telephony

import android.Manifest
import android.content.Context
import android.os.Build
import android.telephony.SmsManager
import com.simbridge.host.service.BridgeEventBus

object SmsController {

    @Suppress("DEPRECATION")
    fun sendSms(
        context: Context,
        address: String,
        body: String,
        simSlot: Int = 0
    ): Result<Unit> {
        if (!ContactsAndHistoryHelper.hasPermission(context, Manifest.permission.SEND_SMS)) {
            return Result.failure(SecurityException("مجوز ارسال پیامک (SEND_SMS) داده نشده است"))
        }
        val cleanAddress = address.trim()
        if (cleanAddress.isEmpty() || body.isEmpty()) {
            return Result.failure(IllegalArgumentException("شماره یا متن پیامک خالی است"))
        }

        return try {
            val sims = ContactsAndHistoryHelper.getActiveSims(context)
            val chosenSim = sims.firstOrNull { it.slot == simSlot } ?: sims.firstOrNull()
            val subId = chosenSim?.subId ?: -1

            val smsManager: SmsManager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val base = context.getSystemService(SmsManager::class.java)
                if (subId > 0) base.createForSubscriptionId(subId) else base
            } else {
                if (subId > 0) SmsManager.getSmsManagerForSubscriptionId(subId) else SmsManager.getDefault()
            }

            val parts = smsManager.divideMessage(body)
            if (parts.size > 1) {
                smsManager.sendMultipartTextMessage(cleanAddress, null, parts, null, null)
            } else {
                smsManager.sendTextMessage(cleanAddress, null, body, null, null)
            }

            BridgeEventBus.addLog("ارسال پیامک به $cleanAddress با سیم‌کارت ${simSlot + 1}")
            Result.success(Unit)
        } catch (e: Exception) {
            BridgeEventBus.addLog("خطا در ارسال پیامک: ${e.message}")
            Result.failure(e)
        }
    }
}
