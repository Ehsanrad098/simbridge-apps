package com.simbridge.host.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.os.Build
import com.simbridge.host.audio.CallAudioEngine
import com.simbridge.host.protocol.ProtocolConstants
import com.simbridge.host.service.BridgeEventBus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList

/**
 * High-throughput Bluetooth LE L2CAP Connection-Oriented Channel (CoC) server.
 * Uses a bounded async outbound channel so L2CAP socket writes never stall CallAudioEngine.
 */
@SuppressLint("MissingPermission")
class BleL2capAudioServer {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var serverSocket: BluetoothServerSocket? = null
    private var acceptJob: Job? = null
    private var writeJob: Job? = null
    private val activeSockets = CopyOnWriteArrayList<BluetoothSocket>()
    private val outboundQueue = Channel<ByteArray>(
        capacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    @Volatile
    var psm: Int = 0
        private set

    fun start(adapter: BluetoothAdapter) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            psm = 0
            return
        }
        stop()

        try {
            val srv = adapter.listenUsingInsecureL2capChannel()
            serverSocket = srv
            psm = srv.psm
            BridgeEventBus.addLog("کانال صوتی بلوتوث L2CAP آماده شد (PSM=$psm)")

            CallAudioEngine.onOutboundMuLawFrame = { mulawFrame ->
                if (activeSockets.isNotEmpty() && mulawFrame.isNotEmpty()) {
                    outboundQueue.trySend(mulawFrame)
                }
            }

            writeJob = scope.launch {
                for (frame in outboundQueue) {
                    if (!isActive) break
                    writeFrameToSockets(frame)
                }
            }

            acceptJob = scope.launch {
                while (isActive) {
                    val client = try {
                        srv.accept()
                    } catch (_: Exception) {
                        break
                    } ?: break

                    activeSockets.add(client)
                    BridgeEventBus.addLog("کانال صوتی مستقیم بلوتوث (L2CAP) با آیفون برقرار شد")
                    launch { handleClientStream(client) }
                }
            }
        } catch (e: Exception) {
            psm = 0
            BridgeEventBus.addLog("عدم پشتیبانی L2CAP روی این دستگاه: ${e.message}")
        }
    }

    private fun handleClientStream(socket: BluetoothSocket) {
        try {
            val input: InputStream = socket.inputStream
            val header = ByteArray(3)
            while (socket.isConnected) {
                if (!readExact(input, header, 3)) break
                if ((header[0].toInt() and 0xFF) != ProtocolConstants.L2CAP_FRAME_MAGIC) continue
                val len = ((header[1].toInt() and 0xFF) shl 8) or (header[2].toInt() and 0xFF)
                if (len <= 0 || len > 2048) continue

                val payload = ByteArray(len)
                if (!readExact(input, payload, len)) break
                CallAudioEngine.writeInboundMuLawFrame(payload)
            }
        } catch (_: Exception) {
        } finally {
            activeSockets.remove(socket)
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun readExact(input: InputStream, target: ByteArray, count: Int): Boolean {
        var offset = 0
        while (offset < count) {
            val n = input.read(target, offset, count - offset)
            if (n <= 0) return false
            offset += n
        }
        return true
    }

    private fun writeFrameToSockets(mulawBytes: ByteArray) {
        if (activeSockets.isEmpty() || mulawBytes.isEmpty()) return
        val len = mulawBytes.size
        val framed = ByteArray(3 + len)
        framed[0] = ProtocolConstants.L2CAP_FRAME_MAGIC.toByte()
        framed[1] = ((len shr 8) and 0xFF).toByte()
        framed[2] = (len and 0xFF).toByte()
        System.arraycopy(mulawBytes, 0, framed, 3, len)

        for (sock in activeSockets) {
            try {
                sock.outputStream.write(framed)
            } catch (_: Exception) {
                activeSockets.remove(sock)
                try { sock.close() } catch (_: Exception) {}
            }
        }
    }

    fun getPsmLittleEndianBytes(): ByteArray {
        val v = psm
        return byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte())
    }

    fun stop() {
        CallAudioEngine.onOutboundMuLawFrame = null
        writeJob?.cancel()
        writeJob = null
        acceptJob?.cancel()
        acceptJob = null
        while (outboundQueue.tryReceive().isSuccess) {}
        for (sock in activeSockets) {
            try { sock.close() } catch (_: Exception) {}
        }
        activeSockets.clear()
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        psm = 0
    }
}
