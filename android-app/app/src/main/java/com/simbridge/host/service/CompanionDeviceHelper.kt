package com.simbridge.host.service

import android.app.Activity
import android.app.role.RoleManager
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.os.Build
import android.telecom.TelecomManager
import com.simbridge.host.telephony.SimBridgeAccessibilityService

/**
 * Helper for Android 8.0+ (API 26+) non-root system capabilities:
 * - CompanionDeviceManager association (grants background execution, Doze exemption & ongoing call access)
 * - RoleManager.ROLE_CALL_SCREENING (instant Caller ID on Android 10+ without replacing stock dialer)
 * - Optional RoleManager.ROLE_DIALER (full InCallService DTMF & Hold support)
 */
object CompanionDeviceHelper {

    fun hasCompanionAssociation(context: Context): Boolean {
        val cdm = context.getSystemService(Context.COMPANION_DEVICE_SERVICE) as? CompanionDeviceManager
            ?: return false
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                cdm.myAssociations.isNotEmpty()
            } else {
                @Suppress("DEPRECATION")
                cdm.associations.isNotEmpty()
            }
        } catch (_: Exception) {
            false
        }
    }

    fun requestCompanionAssociation(
        activity: Activity,
        onChooserReady: (IntentSender) -> Unit
    ) {
        val cdm = activity.getSystemService(Context.COMPANION_DEVICE_SERVICE) as? CompanionDeviceManager
            ?: return

        val bleFilter = BluetoothLeDeviceFilter.Builder().build()
        val request = AssociationRequest.Builder()
            .addDeviceFilter(bleFilter)
            .setSingleDevice(false)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            cdm.associate(
                request,
                activity.mainExecutor,
                object : CompanionDeviceManager.Callback() {
                    override fun onAssociationPending(intentSender: IntentSender) {
                        onChooserReady(intentSender)
                    }

                    override fun onAssociationCreated(associationInfo: AssociationInfo) {
                        BridgeEventBus.addLog("آیفون به عنوان دستگاه همراه (Companion) در اندروید ثبت شد")
                    }

                    override fun onFailure(errorMessage: CharSequence?) {
                        BridgeEventBus.addLog("عدم ثبت Companion: ${errorMessage ?: ""}")
                    }
                }
            )
        } else {
            @Suppress("DEPRECATION")
            cdm.associate(
                request,
                object : CompanionDeviceManager.Callback() {
                    @Deprecated("Deprecated in API 33")
                    override fun onDeviceFound(chooserLauncher: IntentSender) {
                        onChooserReady(chooserLauncher)
                    }

                    override fun onFailure(error: CharSequence?) {
                        BridgeEventBus.addLog("عدم ثبت Companion: ${error ?: ""}")
                    }
                },
                null
            )
        }
    }

    fun createCallScreeningRoleIntent(context: Context): Intent? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val rm = context.getSystemService(Context.ROLE_SERVICE) as? RoleManager ?: return null
        if (!rm.isRoleAvailable(RoleManager.ROLE_CALL_SCREENING) || rm.isRoleHeld(RoleManager.ROLE_CALL_SCREENING)) {
            return null
        }
        return rm.createRequestRoleIntent(RoleManager.ROLE_CALL_SCREENING)
    }

    fun isCallScreeningRoleHeld(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return true
        val rm = context.getSystemService(Context.ROLE_SERVICE) as? RoleManager ?: return false
        return rm.isRoleHeld(RoleManager.ROLE_CALL_SCREENING)
    }

    fun createDefaultDialerRoleIntent(context: Context): Intent? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val rm = context.getSystemService(Context.ROLE_SERVICE) as? RoleManager ?: return null
            if (rm.isRoleHeld(RoleManager.ROLE_DIALER)) return null
            rm.createRequestRoleIntent(RoleManager.ROLE_DIALER)
        } else {
            val tm = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager ?: return null
            if (tm.defaultDialerPackage == context.packageName) return null
            Intent(TelecomManager.ACTION_CHANGE_DEFAULT_DIALER).apply {
                putExtra(TelecomManager.EXTRA_CHANGE_DEFAULT_DIALER_PACKAGE_NAME, context.packageName)
            }
        }
    }

    fun isAccessibilityEnabled(): Boolean = SimBridgeAccessibilityService.isActiveInstance
}
