package com.simbridge.host.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!BridgeForegroundService.isAutoStartEnabled(context)) return

        val svc = Intent(context, BridgeForegroundService::class.java).apply {
            action = BridgeForegroundService.ACTION_START
        }
        ContextCompat.startForegroundService(context, svc)
    }
}
