package com.simbridge.host.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import com.simbridge.host.network.WifiWebSocketServer
import com.simbridge.host.protocol.BleChunker
import com.simbridge.host.protocol.CommandDispatcher
import com.simbridge.host.protocol.ProtocolConstants
import com.simbridge.host.service.BridgeEventBus
import com.simbridge.host.telephony.ContactsAndHistoryHelper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

@SuppressLint("MissingPermission")
class BleGattBridgeServer(
    private val context: Context,
    private val pinProvider: () -> String
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val chunker = BleChunker()

    private var bluetoothManager: BluetoothManager? = null
    private var gattServer: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var eventCharacteristic: BluetoothGattCharacteristic? = null
    private val l2capAudioServer = BleL2capAudioServer()

    private val subscribedDevices = ConcurrentHashMap<String, BluetoothDevice>()
    private val authenticatedAddresses = ConcurrentHashMap.newKeySet<String>()
    private val deviceMtu = ConcurrentHashMap<String, Int>()
    private val notifySendMutex = Mutex()
    private val pendingNotifyAck = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            BridgeEventBus.updateUi { it.copy(bleAdvertising = true) }
            BridgeEventBus.addLog("انتشار بلوتوث کم‌مصرف (BLE) فعال شد")
        }

        override fun onStartFailure(errorCode: Int) {
            BridgeEventBus.updateUi { it.copy(bleAdvertising = false) }
            BridgeEventBus.addLog("خطا در انتشار بلوتوث BLE (کد: $errorCode)")
        }
    }

    private val gattCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            val addr = device.address ?: return
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                BridgeEventBus.addLog("دستگاه بلوتوث متصل شد: $addr")
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                subscribedDevices.remove(addr)
                authenticatedAddresses.remove(addr)
                deviceMtu.remove(addr)
                updateBleClientCount()
                BridgeEventBus.addLog("دستگاه بلوتوث قطع شد: $addr")
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            device.address?.let { addr ->
                deviceMtu[addr] = mtu
            }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            device.address?.let { addr ->
                pendingNotifyAck.remove(addr)?.complete(status == BluetoothGatt.GATT_SUCCESS)
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            if (descriptor.uuid == ProtocolConstants.CCCD_UUID) {
                val enabled = value != null && value.isNotEmpty() && value[0].toInt() != 0
                if (enabled) {
                    subscribedDevices[device.address] = device
                } else {
                    subscribedDevices.remove(device.address)
                    authenticatedAddresses.remove(device.address)
                }
                updateBleClientCount()
            }
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            }
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic
        ) {
            val payload = when (characteristic.uuid) {
                ProtocolConstants.BLE_L2CAP_PSM_CHAR_UUID -> l2capAudioServer.getPsmLittleEndianBytes()
                ProtocolConstants.BLE_HOST_INFO_CHAR_UUID -> {
                    val ips = WifiWebSocketServer.detectAllLocalIpv4s()
                    val text = if (ips.isEmpty()) "0.0.0.0:${ProtocolConstants.DEFAULT_PORT}"
                    else ips.joinToString(",") { "$it:${ProtocolConstants.DEFAULT_PORT}" }
                    text.toByteArray(Charsets.UTF_8)
                }
                else -> ByteArray(0)
            }
            val sliced = if (offset in payload.indices) payload.copyOfRange(offset, payload.size) else ByteArray(0)
            gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, sliced)
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            }
            if (characteristic.uuid != ProtocolConstants.BLE_COMMAND_CHAR_UUID || value == null) return

            val address = device.address ?: return
            val fullJson = chunker.decodeChunk(address, value) ?: return

            scope.launch {
                val msg = try {
                    JSONObject(fullJson)
                } catch (_: Exception) {
                    null
                } ?: return@launch

                val isAuthed = authenticatedAddresses.contains(address)
                val reply = CommandDispatcher.handleClientMessage(
                    context = context,
                    msg = msg,
                    expectedPin = pinProvider(),
                    isAuthenticated = isAuthed,
                    isBleTransport = true,
                    onAuthenticated = {
                        authenticatedAddresses.add(address)
                        subscribedDevices[address] = device
                        updateBleClientCount()
                        BridgeEventBus.addLog("آیفون از طریق بلوتوث (BLE) احراز هویت شد")
                    }
                )

                if (reply != null) {
                    sendToDevice(device, reply.toString())
                }
            }
        }
    }

    fun start() {
        if (!hasBlePermissions()) {
            BridgeEventBus.addLog("مجوزهای بلوتوث (Advertise/Connect) هنوز اعطا نشده‌اند")
            return
        }

        val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return
        val adapter: BluetoothAdapter = bm.adapter ?: return
        if (!adapter.isEnabled) {
            BridgeEventBus.addLog("بلوتوث گوشی اندروید خاموش است؛ برای اتصال BLE روشن کنید")
            return
        }

        bluetoothManager = bm
        try {
            val server = bm.openGattServer(context, gattCallback) ?: return
            val service = BluetoothGattService(
                ProtocolConstants.BLE_SERVICE_UUID,
                BluetoothGattService.SERVICE_TYPE_PRIMARY
            )

            val eventChar = BluetoothGattCharacteristic(
                ProtocolConstants.BLE_EVENT_CHAR_UUID,
                BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_READ
            )
            val cccd = BluetoothGattDescriptor(
                ProtocolConstants.CCCD_UUID,
                BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
            )
            eventChar.addDescriptor(cccd)

            val commandChar = BluetoothGattCharacteristic(
                ProtocolConstants.BLE_COMMAND_CHAR_UUID,
                BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE
            )

            val l2capPsmChar = BluetoothGattCharacteristic(
                ProtocolConstants.BLE_L2CAP_PSM_CHAR_UUID,
                BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ
            )

            val hostInfoChar = BluetoothGattCharacteristic(
                ProtocolConstants.BLE_HOST_INFO_CHAR_UUID,
                BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ
            )

            l2capAudioServer.start(adapter)

            service.addCharacteristic(eventChar)
            service.addCharacteristic(commandChar)
            service.addCharacteristic(l2capPsmChar)
            service.addCharacteristic(hostInfoChar)
            server.addService(service)

            gattServer = server
            eventCharacteristic = eventChar

            val leAdvertiser = adapter.bluetoothLeAdvertiser
            if (leAdvertiser != null) {
                val settings = AdvertiseSettings.Builder()
                    .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                    .setConnectable(true)
                    .setTimeout(0)
                    .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                    .build()

                val data = AdvertiseData.Builder()
                    .setIncludeDeviceName(false)
                    .addServiceUuid(ParcelUuid(ProtocolConstants.BLE_SERVICE_UUID))
                    .build()

                val scanResponse = AdvertiseData.Builder()
                    .setIncludeDeviceName(true)
                    .build()

                leAdvertiser.startAdvertising(settings, data, scanResponse, advertiseCallback)
                advertiser = leAdvertiser
            }
        } catch (e: Exception) {
            BridgeEventBus.addLog("خطا در راه‌اندازی سرور BLE: ${e.message}")
        }
    }

    suspend fun broadcast(event: JSONObject) {
        val type = event.optString("type")
        // Skip high-frequency audio chunks over BLE GATT (handled by BLE L2CAP channel instead)
        if (type == "audio_chunk" || type == "audio_mulaw") return

        val jsonText = event.toString()
        for ((addr, device) in subscribedDevices) {
            if (!authenticatedAddresses.contains(addr)) continue
            sendToDevice(device, jsonText)
        }
    }

    private suspend fun sendToDevice(device: BluetoothDevice, jsonText: String) {
        val server = gattServer ?: return
        val characteristic = eventCharacteristic ?: return
        val addr = device.address ?: return
        val mtu = deviceMtu[addr] ?: 185
        val maxSlice = (mtu - 7).coerceIn(16, 180)
        val packets = try {
            chunker.encode(jsonText, maxSlice)
        } catch (_: Exception) {
            return
        }

        notifySendMutex.withLock {
            for (pkt in packets) {
                try {
                    val ack = CompletableDeferred<Boolean>()
                    pendingNotifyAck[addr] = ack
                    val initiated = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        server.notifyCharacteristicChanged(device, characteristic, false, pkt) == BluetoothStatusCodes.SUCCESS
                    } else {
                        @Suppress("DEPRECATION")
                        characteristic.value = pkt
                        @Suppress("DEPRECATION")
                        server.notifyCharacteristicChanged(device, characteristic, false)
                    }
                    if (!initiated) {
                        pendingNotifyAck.remove(addr)
                        delay(20)
                        continue
                    }
                    withTimeoutOrNull(180L) { ack.await() }
                    pendingNotifyAck.remove(addr)
                } catch (_: Exception) {
                    pendingNotifyAck.remove(addr)
                    break
                }
            }
        }
    }

    fun stop() {
        l2capAudioServer.stop()
        try {
            advertiser?.stopAdvertising(advertiseCallback)
        } catch (_: Exception) {
        }
        try {
            gattServer?.close()
        } catch (_: Exception) {
        }
        advertiser = null
        gattServer = null
        subscribedDevices.clear()
        authenticatedAddresses.clear()
        BridgeEventBus.updateUi { it.copy(bleAdvertising = false, bleClients = 0) }
    }

    private fun updateBleClientCount() {
        BridgeEventBus.updateUi { it.copy(bleClients = authenticatedAddresses.size) }
    }

    private fun hasBlePermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContactsAndHistoryHelper.hasPermission(context, Manifest.permission.BLUETOOTH_ADVERTISE) &&
                ContactsAndHistoryHelper.hasPermission(context, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            true
        }
    }
}
