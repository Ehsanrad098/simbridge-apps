package com.simbridge.host.service

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class BridgeUiState(
    val running: Boolean = false,
    val localIp: String = "0.0.0.0",
    val port: Int = 8765,
    val pin: String = "1234",
    val wifiClients: Int = 0,
    val bleClients: Int = 0,
    val bleAdvertising: Boolean = false,
    val callState: String = "idle",
    val activeNumber: String? = null,
    val audioActive: Boolean = false,
    val logs: List<String> = emptyList()
)

object BridgeEventBus {
    private val _outboundEvents = MutableSharedFlow<JSONObject>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val outboundEvents: SharedFlow<JSONObject> = _outboundEvents

    private val _outboundAudioJson = MutableSharedFlow<JSONObject>(
        extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val outboundAudioJson: SharedFlow<JSONObject> = _outboundAudioJson

    private val _uiState = MutableStateFlow(BridgeUiState())
    val uiState: StateFlow<BridgeUiState> = _uiState

    fun emitToClients(payload: JSONObject) {
        _outboundEvents.tryEmit(payload)
    }

    fun emitAudioToClients(payload: JSONObject) {
        _outboundAudioJson.tryEmit(payload)
    }

    fun updateUi(transform: (BridgeUiState) -> BridgeUiState) {
        _uiState.value = transform(_uiState.value)
    }

    fun addLog(message: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val entry = "[$time] $message"
        _uiState.value = _uiState.value.let { current ->
            current.copy(logs = (listOf(entry) + current.logs).take(60))
        }
    }
}
