package com.simbridge.host.network

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.simbridge.host.protocol.CommandDispatcher
import com.simbridge.host.protocol.OtpExtractor
import com.simbridge.host.protocol.ProtocolConstants
import com.simbridge.host.service.BridgeEventBus
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.time.Duration
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

class WifiWebSocketServer(
    private val context: Context,
    private val port: Int = ProtocolConstants.DEFAULT_PORT,
    private val pinProvider: () -> String
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var engine: CIOApplicationEngine? = null
    private var nsdManager: NsdManager? = null
    private var registrationListener: NsdManager.RegistrationListener? = null

    private val sessionLocks = ConcurrentHashMap<DefaultWebSocketServerSession, Mutex>()

    fun start() {
        if (engine != null) return

        val server = embeddedServer(CIO, port = port, host = "0.0.0.0") {
            install(WebSockets) {
                pingPeriod = Duration.ofSeconds(15)
                timeout = Duration.ofSeconds(45)
                maxFrameSize = 2 * 1024 * 1024L
            }

            routing {
                get("/") {
                    val html = loadWebAsset("web/index.html")
                    call.respondText(html, ContentType.Text.Html)
                }

                get("/health") {
                    call.respondText(
                        JSONObject()
                            .put("service", "SimBridge")
                            .put("version", "2.0.0")
                            .toString(),
                        ContentType.Application.Json,
                        HttpStatusCode.OK
                    )
                }

                webSocket("/ws") {
                    var authed = false
                    val writeMutex = Mutex()
                    val queryPin = call.request.queryParameters["pin"]
                        ?.let { OtpExtractor.normalizeDigits(it.trim()) }

                    if (!queryPin.isNullOrEmpty() && queryPin == pinProvider()) {
                        authed = true
                        sessionLocks[this] = writeMutex
                        updateClientCount()
                        BridgeEventBus.addLog("اتصال جدید از طریق وای‌فای/هات‌اسپات برقرار شد")
                        sendSafe(this, writeMutex, CommandDispatcher.buildDeviceStatusJson(context, "auth_result").toString())
                    }

                    try {
                        for (frame in incoming) {
                            if (frame is Frame.Text) {
                                val raw = frame.readText()
                                val json = try {
                                    JSONObject(raw)
                                } catch (_: Exception) {
                                    null
                                } ?: continue

                                // Avoid double auth_result if queryPin already authenticated this socket
                                if (authed && json.optString("type") == "auth") {
                                    continue
                                }

                                val reply = CommandDispatcher.handleClientMessage(
                                    context = context,
                                    msg = json,
                                    expectedPin = pinProvider(),
                                    isAuthenticated = authed,
                                    isBleTransport = false,
                                    onAuthenticated = {
                                        authed = true
                                        sessionLocks[this] = writeMutex
                                        updateClientCount()
                                        BridgeEventBus.addLog("آیفون از طریق وای‌فای احراز هویت شد")
                                    }
                                )
                                if (reply != null) {
                                    sendSafe(this, writeMutex, reply.toString())
                                }
                            }
                        }
                    } catch (_: Exception) {
                    } finally {
                        if (sessionLocks.remove(this) != null) {
                            updateClientCount()
                            BridgeEventBus.addLog("یک کلاینت وای‌فای قطع شد")
                        }
                    }
                }
            }
        }

        engine = server
        scope.launch {
            try {
                server.start(wait = false)
                registerMdnsService()
                val ip = detectBestLocalIpv4()
                BridgeEventBus.updateUi { it.copy(localIp = ip, port = port) }
                BridgeEventBus.addLog("سرور وای‌فای روی آدرس http://$ip:$port فعال شد")
            } catch (e: Exception) {
                BridgeEventBus.addLog("خطا در اجرای سرور وای‌فای: ${e.message}")
            }
        }
    }

    private suspend fun sendSafe(
        session: DefaultWebSocketServerSession,
        mutex: Mutex,
        text: String
    ): Boolean {
        return try {
            mutex.withLock {
                session.send(text)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    suspend fun broadcast(event: JSONObject) {
        if (sessionLocks.isEmpty()) return
        val text = event.toString()
        val dead = ArrayList<DefaultWebSocketServerSession>()
        for ((session, mutex) in sessionLocks) {
            if (!sendSafe(session, mutex, text)) {
                dead.add(session)
            }
        }
        if (dead.isNotEmpty()) {
            dead.forEach { sessionLocks.remove(it) }
            updateClientCount()
        }
    }

    fun refreshLocalIp() {
        val ip = detectBestLocalIpv4()
        BridgeEventBus.updateUi { it.copy(localIp = ip) }
    }

    fun stop() {
        unregisterMdnsService()
        sessionLocks.clear()
        updateClientCount()
        try {
            engine?.stop(500, 1000)
        } catch (_: Exception) {
        }
        engine = null
    }

    private fun updateClientCount() {
        BridgeEventBus.updateUi { it.copy(wifiClients = sessionLocks.size) }
    }

    private fun loadWebAsset(assetPath: String): String {
        return try {
            context.assets.open(assetPath).bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: Exception) {
            "<html><body dir='rtl'><h2>سیم‌بریج فعال است</h2></body></html>"
        }
    }

    private fun registerMdnsService() {
        try {
            val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
            val info = NsdServiceInfo().apply {
                serviceName = ProtocolConstants.MDNS_SERVICE_NAME
                serviceType = ProtocolConstants.MDNS_SERVICE_TYPE
                setPort(this@WifiWebSocketServer.port)
            }
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {}
                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
                override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {}
                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
            }
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
            nsdManager = nsd
            registrationListener = listener
        } catch (_: Exception) {
        }
    }

    private fun unregisterMdnsService() {
        try {
            val listener = registrationListener
            if (listener != null) {
                nsdManager?.unregisterService(listener)
            }
        } catch (_: Exception) {
        }
        registrationListener = null
    }

    companion object {
        fun detectAllLocalIpv4s(): List<String> {
            return try {
                val candidates = ArrayList<Pair<Int, String>>()
                val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
                for (nif in interfaces) {
                    if (!nif.isUp || nif.isLoopback) continue
                    val name = nif.name.lowercase()
                    if (name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("tun")) continue

                    for (addr in Collections.list(nif.inetAddresses)) {
                        if (addr !is Inet4Address || addr.isLoopbackAddress) continue
                        val ip = addr.hostAddress ?: continue
                        val priority = when {
                            name.contains("ap") || name.contains("swlan") || ip.startsWith("192.168.43.") -> 100
                            name.startsWith("wlan") -> 90
                            ip.startsWith("192.168.") || ip.startsWith("172.") || ip.startsWith("10.") -> 70
                            else -> 30
                        }
                        candidates.add(priority to ip)
                    }
                }
                candidates.sortedByDescending { it.first }.map { it.second }.distinct()
            } catch (_: Exception) {
                emptyList()
            }
        }

        fun detectBestLocalIpv4(): String {
            return detectAllLocalIpv4s().firstOrNull() ?: "0.0.0.0"
        }
    }
}
