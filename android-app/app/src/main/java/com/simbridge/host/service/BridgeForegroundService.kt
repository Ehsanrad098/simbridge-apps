package com.simbridge.host.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.simbridge.host.R
import com.simbridge.host.ble.BleGattBridgeServer
import com.simbridge.host.network.WifiWebSocketServer
import com.simbridge.host.protocol.CommandDispatcher
import com.simbridge.host.protocol.ProtocolConstants
import com.simbridge.host.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class BridgeForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var wifiServer: WifiWebSocketServer? = null
    private var bleServer: BleGattBridgeServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopBridge()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RESTART_BLE -> {
                bleServer?.stop()
                bleServer?.start()
                return START_STICKY
            }
        }

        val notification = buildNotification("سرویس انتقال تماس و پیامک فعال است")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        startBridgeIfNeeded()
        return START_STICKY
    }

    private fun startBridgeIfNeeded() {
        if (wifiServer != null) return

        setAutoStartEnabled(this, true)
        acquireLocks()

        val ws = WifiWebSocketServer(
            context = applicationContext,
            port = ProtocolConstants.DEFAULT_PORT,
            pinProvider = { getSavedPin(applicationContext) }
        )
        val ble = BleGattBridgeServer(
            context = applicationContext,
            pinProvider = { getSavedPin(applicationContext) }
        )

        wifiServer = ws
        bleServer = ble

        BridgeEventBus.updateUi {
            it.copy(
                running = true,
                pin = getSavedPin(applicationContext),
                port = ProtocolConstants.DEFAULT_PORT
            )
        }

        ws.start()
        ble.start()

        // Forward all telephony / SMS / call events to both Wi-Fi and BLE clients
        serviceScope.launch {
            BridgeEventBus.outboundEvents.collect { event ->
                launch { ws.broadcast(event) }
                launch { ble.broadcast(event) }
            }
        }

        // Send audio frames strictly sequentially in order over Wi-Fi WebSocket
        serviceScope.launch {
            BridgeEventBus.outboundAudioJson.collect { audioEvent ->
                ws.broadcast(audioEvent)
            }
        }

        // Periodic IP & device battery heartbeat every 30s
        serviceScope.launch {
            while (isActive) {
                delay(30_000L)
                ws.refreshLocalIp()
                val statusJson = CommandDispatcher.buildDeviceStatusJson(applicationContext, "status")
                ws.broadcast(statusJson)
            }
        }
    }

    private fun stopBridge() {
        setAutoStartEnabled(this, false)
        wifiServer?.stop()
        bleServer?.stop()
        wifiServer = null
        bleServer = null
        releaseLocks()
        BridgeEventBus.updateUi {
            it.copy(
                running = false,
                wifiClients = 0,
                bleClients = 0,
                bleAdvertising = false
            )
        }
        BridgeEventBus.addLog("سرویس سیم‌بریج متوقف شد")
    }

    override fun onDestroy() {
        wifiServer?.stop()
        bleServer?.stop()
        releaseLocks()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun acquireLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SimBridge::HostWakeLock")?.apply {
                setReferenceCounted(false)
                acquire()
            }
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm?.createWifiLock(lockMode, "SimBridge::HostWifiLock")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
        wifiLock = null
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "سرویس سیم‌بریج",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "فعال نگه داشتن ارتباط بلوتوث و وای‌فای با آیفون"
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_app_logo)
            .setContentTitle("سیم‌بریج فعال است")
            .setContentText(contentText)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "simbridge_foreground"
        private const val NOTIFICATION_ID = 1001
        private const val PREFS_NAME = "simbridge_prefs"
        private const val KEY_PIN = "auth_pin"
        private const val KEY_AUTO_START = "auto_start"

        const val ACTION_START = "com.simbridge.host.START"
        const val ACTION_STOP = "com.simbridge.host.STOP"
        const val ACTION_RESTART_BLE = "com.simbridge.host.RESTART_BLE"

        fun getSavedPin(context: Context): String {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return prefs.getString(KEY_PIN, "1234") ?: "1234"
        }

        fun savePin(context: Context, pin: String) {
            val clean = pin.filter { it.isDigit() }.take(8).ifEmpty { "1234" }
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_PIN, clean)
                .apply()
            BridgeEventBus.updateUi { it.copy(pin = clean) }
        }

        fun isAutoStartEnabled(context: Context): Boolean {
            return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_AUTO_START, false)
        }

        private fun setAutoStartEnabled(context: Context, enabled: Boolean) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_AUTO_START, enabled)
                .apply()
        }
    }
}
