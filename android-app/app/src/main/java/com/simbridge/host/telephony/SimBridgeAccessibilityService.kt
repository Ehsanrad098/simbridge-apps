package com.simbridge.host.telephony

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent

/**
 * Optional Android 8–10 AccessibilityService.
 * When enabled by the user on unrooted Android 8/9/10 phones, Android's AudioPolicy
 * permits background capture from VOICE_RECOGNITION / VOICE_CALL during active cellular calls.
 */
class SimBridgeAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        super.onServiceConnected()
        isActiveInstance = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Passive service — does not read screen text or touch UI elements
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        isActiveInstance = false
        super.onDestroy()
    }

    companion object {
        @Volatile
        var isActiveInstance: Boolean = false
            private set
    }
}
