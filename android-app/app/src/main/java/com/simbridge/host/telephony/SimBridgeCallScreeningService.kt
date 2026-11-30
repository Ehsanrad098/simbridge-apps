package com.simbridge.host.telephony

import android.telecom.Call
import android.telecom.CallScreeningService

/**
 * Android 10+ CallScreeningService (`ROLE_CALL_SCREENING`).
 * Allows SimBridge to receive the exact incoming phone number instantly on Android 10–16
 * WITHOUT replacing the user's stock Samsung/Xiaomi/Google Phone dialer!
 */
class SimBridgeCallScreeningService : CallScreeningService() {
    override fun onScreenCall(callDetails: Call.Details) {
        val number = callDetails.handle?.schemeSpecificPart
        if (!number.isNullOrBlank()) {
            CallController.onScreenedIncomingCall(applicationContext, number)
        }
        // Always allow the call untouched with zero delay
        respondToCall(callDetails, CallResponse.Builder().build())
    }
}
