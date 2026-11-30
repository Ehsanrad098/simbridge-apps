package com.simbridge.host.telephony

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import com.simbridge.host.service.BridgeEventBus
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

object SmsController {

    private const val ACTION_SMS_SENT = "com.simbridge.host.SMS_SENT_STATUS"

    @Suppress("DEPRECATION", "UnspecifiedRegisterReceiverFlag")
    fun sendSms(
        context: Context,
        address: String,
        body: String,
        simSlot: Int = 0
    ): Result<Unit> {
        if (!ContactsAndHistoryHelper.hasPermission(context, Manifest.permission.SEND_SMS)) {
            return Result.failure(SecurityException("مجوز ارسال پیامک (SEND_SMS) داده نشده است"))
        }
        val cleanAddress = address.filter { it.isDigit() || it == '+' }.trim()
        if (cleanAddress.isEmpty() || body.isEmpty()) {
            return Result.failure(IllegalArgumentException("شماره یا متن پیامک خالی است"))
        }

        return try {
            val sims = ContactsAndHistoryHelper.getActiveSims(context)
            val chosenSim = sims.firstOrNull { it.slot == simSlot } ?: sims.firstOrNull()
            var subId = chosenSim?.subId ?: -1
            if (subId <= 0) {
                subId = SubscriptionManager.getDefaultSmsSubscriptionId()
            }

            val smsManager: SmsManager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val base = context.getSystemService(SmsManager::class.java)
                if (subId > 0) base.createForSubscriptionId(subId) else base
            } else {
                if (subId > 0) SmsManager.getSmsManagerForSubscriptionId(subId) else SmsManager.getDefault()
            }

            val reqCode = (System.currentTimeMillis() and 0xFFFF).toInt()
            val latch = CountDownLatch(1)
            val resultCodeHolder = AtomicInteger(Activity.RESULT_OK)
            val uniqueAction = "$ACTION_SMS_SENT.$reqCode"

            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    resultCodeHolder.set(resultCode)
                    latch.countDown()
                }
            }

            val appCtx = context.applicationContext
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appCtx.registerReceiver(receiver, IntentFilter(uniqueAction), Context.RECEIVER_NOT_EXPORTED)
            } else {
                appCtx.registerReceiver(receiver, IntentFilter(uniqueAction))
            }

            val sentIntent = PendingIntent.getBroadcast(
                appCtx,
                reqCode,
                Intent(uniqueAction).setPackage(appCtx.packageName),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )

            try {
                val parts = smsManager.divideMessage(body)
                if (parts.size > 1) {
                    val sentIntents = ArrayList<PendingIntent>(parts.size).apply {
                        add(sentIntent)
                        repeat(parts.size - 1) { add(sentIntent) }
                    }
                    smsManager.sendMultipartTextMessage(cleanAddress, null, parts, sentIntents, null)
                } else {
                    smsManager.sendTextMessage(cleanAddress, null, body, sentIntent, null)
                }

                // Wait briefly (up to 4s) for carrier dispatch confirmation
                latch.await(4, TimeUnit.SECONDS)
            } finally {
                try { appCtx.unregisterReceiver(receiver) } catch (_: Exception) {}
            }

            val code = resultCodeHolder.get()
            if (code == Activity.RESULT_OK) {
                BridgeEventBus.addLog("پیامک به $cleanAddress ارسال شد")
                Result.success(Unit)
            } else {
                val errMsg = "خطای شبکه/سیم‌کارت در ارسال پیامک (کد $code)"
                BridgeEventBus.addLog(errMsg)
                Result.failure(RuntimeException(errMsg))
            }
        } catch (e: Exception) {
            BridgeEventBus.addLog("خطا در ارسال پیامک: ${e.message}")
            Result.failure(e)
        }
    }
}
