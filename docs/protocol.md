# SimBridge Protocol v1 — Dual Wi-Fi & Bluetooth LE Specification

SimBridge connects an **Android Host Phone** (holding active SIM card(s)) to an **iPhone Client** using a hybrid **Wi-Fi/Hotspot + Bluetooth Low Energy (BLE)** transport.

## Why Hybrid Wi-Fi + BLE?
1. **Bluetooth LE (`CoreBluetooth` / `BluetoothGattServer`)**:
   - Works completely without Wi-Fi or Hotspot.
   - Crucially on iOS, `bluetooth-central` background mode wakes the iPhone app even when the screen has been locked for hours—allowing real-time **CallKit incoming call screens** and **SMS/OTP notifications** without requiring internet or Apple Push Notification servers (APNs).
2. **Wi-Fi / Hotspot (`WebSocket` + `mDNS/Bonjour`)**:
   - Auto-discovered via `_simbridge._tcp.` on port `8765`.
   - High-speed sync of full SMS conversation history, Call Logs, Contacts, dual-SIM status, and experimental Speakerphone PCM audio streaming.
   - Also hosts a built-in Persian RTL Web App (`http://<android-ip>:8765/`) for instant browser fallback.

---

## 1. BLE GATT Profile
- **Service UUID**: `7B4A1000-9F2C-4E81-B5D0-31E8A9C00001`
- **Event Notify Characteristic (Android -> iPhone)**: `7B4A1001-9F2C-4E81-B5D0-31E8A9C00001` (`READ | NOTIFY`)
- **Command Write Characteristic (iPhone -> Android)**: `7B4A1002-9F2C-4E81-B5D0-31E8A9C00001` (`WRITE | WRITE_NO_RESPONSE`)

### BLE Chunk Framing (4-Byte Header)
Because Persian UTF-8 SMS messages can exceed a single BLE MTU packet:
- `Byte 0`: `msgId` (`0..255` rolling packet group ID)
- `Byte 1`: `chunkIndex` (`0..totalChunks - 1`)
- `Byte 2`: `totalChunks` (`1..255`)
- `Byte 3`: `flags` (`0x01` = UTF-8 JSON payload)
- `Bytes 4..N`: Slice of UTF-8 encoded JSON bytes

---

## 2. WebSocket & HTTP Endpoints
- **HTTP Web UI**: `GET http://<android-ip>:8765/`
- **WebSocket**: `ws://<android-ip>:8765/ws`
- **mDNS / Bonjour Service**: `_simbridge._tcp.` (Port `8765`)

---

## 3. JSON Message Payloads (Shared Across WebSocket & BLE)

### Authentication & Status
- **Client -> Android**:
  ```json
  { "type": "auth", "pin": "1234", "clientName": "iPhone" }
  ```
- **Android -> Client**:
  ```json
  {
    "type": "auth_result",
    "ok": true,
    "deviceName": "Samsung Galaxy",
    "battery": 88,
    "charging": false,
    "callState": "idle",
    "sims": [
      { "slot": 0, "subId": 1, "carrier": "IR-MCI" },
      { "slot": 1, "subId": 2, "carrier": "Irancell" }
    ]
  }
  ```

### Calls & Remote Call Control
- **Android -> Client (`call_state`)**:
  ```json
  {
    "type": "call_state",
    "callId": "550e8400-e29b-41d4-a716-446655440000",
    "state": "ringing",
    "number": "+989123456789",
    "contactName": "علی محمدی",
    "simSlot": 0,
    "speaker": false,
    "muted": false,
    "audioStream": false
  }
  ```
  *States*: `"idle"` | `"ringing"` | `"dialing"` | `"active"` | `"ended"`

- **Client -> Android (`call_action` / `dial`)**:
  ```json
  { "type": "call_action", "action": "answer" }
  { "type": "call_action", "action": "hangup" }
  { "type": "call_action", "action": "speaker", "enabled": true }
  { "type": "call_action", "action": "mute", "enabled": true }
  { "type": "call_action", "action": "dtmf", "digit": "1" }
  { "type": "call_action", "action": "audio_stream", "enabled": true }
  { "type": "dial", "number": "09123456789", "simSlot": 0 }
  ```

### SMS & OTP Extraction
- **Android -> Client (`sms_incoming`)**:
  ```json
  {
    "type": "sms_incoming",
    "id": "1042",
    "threadId": "25",
    "address": "+989123456789",
    "contactName": "بانک ملت",
    "body": "رمز دوم پویا: ۴۸۲۹۱۰",
    "timestamp": 1732960000000,
    "simSlot": 0,
    "otp": "482910"
  }
  ```
- **Client -> Android (`sms_send`)**:
  ```json
  {
    "type": "sms_send",
    "tempId": "tmp-991",
    "address": "+989123456789",
    "body": "سلام، پیام شما دریافت شد.",
    "simSlot": 0
  }
  ```
- **Android -> Client (`sms_sent`)**:
  ```json
  {
    "type": "sms_sent",
    "tempId": "tmp-991",
    "ok": true,
    "address": "+989123456789",
    "timestamp": 1732960002000
  }
  ```

### History & Contact Synchronization (Wi-Fi)
- **Client -> Android**:
  ```json
  { "type": "sync_request", "limit": 80 }
  { "type": "thread_request", "address": "+989123456789", "threadId": "25" }
  ```
- **Android -> Client**:
  ```json
  { "type": "sync_data", "threads": [...], "callLogs": [...], "contacts": [...] }
  { "type": "thread_messages", "address": "+989123456789", "threadId": "25", "messages": [...] }
  ```

### Optional Speakerphone Ambient Audio Stream (Wi-Fi)
- **Bidirectional (`audio_chunk`)**:
  ```json
  { "type": "audio_chunk", "sampleRate": 16000, "pcmBase64": "..." }
  ```
