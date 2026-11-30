package com.simbridge.host.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.SimCard
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.simbridge.host.network.WifiWebSocketServer
import com.simbridge.host.service.BridgeEventBus
import com.simbridge.host.service.BridgeForegroundService
import com.simbridge.host.service.CompanionDeviceHelper
import com.simbridge.host.telephony.ContactsAndHistoryHelper

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        BridgeEventBus.updateUi {
            it.copy(
                pin = BridgeForegroundService.getSavedPin(this),
                localIp = WifiWebSocketServer.detectBestLocalIpv4()
            )
        }

        setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                MaterialTheme(
                    colorScheme = darkColorScheme(
                        primary = Color(0xFF38BDF8),
                        secondary = Color(0xFF22C55E),
                        background = Color(0xFF0B1120),
                        surface = Color(0xFF162033)
                    )
                ) {
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = MaterialTheme.colorScheme.background
                    ) {
                        SimBridgeHostScreen()
                    }
                }
            }
        }
    }
}

@Composable
fun SimBridgeHostScreen() {
    val context = LocalContext.current
    val uiState by BridgeEventBus.uiState.collectAsState()
    var pinInput by remember(uiState.pin) { mutableStateOf(uiState.pin) }
    var permissionsTick by remember { mutableStateOf(0) }

    val requiredPermissions = remember {
        buildList {
            add(Manifest.permission.READ_PHONE_STATE)
            add(Manifest.permission.READ_CALL_LOG)
            add(Manifest.permission.ANSWER_PHONE_CALLS)
            add(Manifest.permission.CALL_PHONE)
            add(Manifest.permission.RECEIVE_SMS)
            add(Manifest.permission.READ_SMS)
            add(Manifest.permission.SEND_SMS)
            add(Manifest.permission.READ_CONTACTS)
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_ADVERTISE)
                add(Manifest.permission.BLUETOOTH_CONNECT)
                add(Manifest.permission.BLUETOOTH_SCAN)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    val missingCount = remember(permissionsTick, uiState.running) {
        requiredPermissions.count { !ContactsAndHistoryHelper.hasPermission(context, it) }
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        permissionsTick++
        if (uiState.running) {
            context.startService(
                Intent(context, BridgeForegroundService::class.java).apply {
                    action = BridgeForegroundService.ACTION_REFRESH_PERMISSIONS
                }
            )
        }
    }

    val roleLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        permissionsTick++
    }

    val companionChooserLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) {
        permissionsTick++
    }

    val sims = remember(permissionsTick, uiState.running) {
        ContactsAndHistoryHelper.getActiveSims(context)
    }

    val pairingUrl = "simbridge://${uiState.localIp}:${uiState.port}?pin=${uiState.pin}"
    val qrBitmap = remember(pairingUrl) { generateQrBitmap(pairingUrl, 420) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Header Card
        Card(
            colors = CardDefaults.cardColors(containerColor = Color(0xFF162033)),
            shape = RoundedCornerShape(20.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(18.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column {
                        Text(
                            text = "سیم‌بریج (میزبان اندروید)",
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White
                        )
                        Text(
                            text = if (uiState.running) "آماده انتقال زنگ و پیامک به آیفون" else "سرویس متوقف است",
                            fontSize = 13.sp,
                            color = if (uiState.running) Color(0xFF4ADE80) else Color(0xFF94A3B8)
                        )
                    }
                    Box(
                        modifier = Modifier
                            .size(14.dp)
                            .clip(CircleShape)
                            .background(if (uiState.running) Color(0xFF22C55E) else Color(0xFFEF4444))
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))

                Button(
                    onClick = {
                        if (!uiState.running) {
                            if (missingCount > 0) {
                                permLauncher.launch(requiredPermissions.toTypedArray())
                            }
                            val startIntent = Intent(context, BridgeForegroundService::class.java).apply {
                                action = BridgeForegroundService.ACTION_START
                            }
                            ContextCompat.startForegroundService(context, startIntent)
                        } else {
                            val stopIntent = Intent(context, BridgeForegroundService::class.java).apply {
                                action = BridgeForegroundService.ACTION_STOP
                            }
                            context.startService(stopIntent)
                        }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (uiState.running) Color(0xFFEF4444) else Color(0xFF22C55E)
                    ),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp)
                ) {
                    Icon(Icons.Default.PowerSettingsNew, contentDescription = null, tint = Color.White)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (uiState.running) "توقف سرویس سیم‌بریج" else "شروع سرویس (وای‌فای + بلوتوث)",
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                }
            }
        }

        // Permissions & Battery Optimization Card
        if (missingCount > 0 || !isIgnoringBatteryOptimizations(context)) {
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF2B1F1A)),
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Security, contentDescription = null, tint = Color(0xFFFBBF24))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "دسترسی‌های ضروری برای کارکرد بی‌وقفه",
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFFFDE68A)
                        )
                    }
                    if (missingCount > 0) {
                        Button(
                            onClick = { permLauncher.launch(requiredPermissions.toTypedArray()) },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("اعطای دسترسی تماس، پیامک و بلوتوث ($missingCount مورد باقی‌مانده)")
                        }
                    }
                    if (!isIgnoringBatteryOptimizations(context)) {
                        OutlinedButton(
                            onClick = { requestIgnoreBatteryOptimizations(context) },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("غیرفعال کردن محدودیت باتری (برای قطع نشدن در جیب)", color = Color(0xFFFDE68A))
                        }
                    }
                }
            }
        }

        // Connection Info + QR Card
        Card(
            colors = CardDefaults.cardColors(containerColor = Color(0xFF162033)),
            shape = RoundedCornerShape(20.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    StatusPill(
                        icon = Icons.Default.Wifi,
                        label = "وای‌فای: ${uiState.wifiClients} متصل",
                        active = uiState.wifiClients > 0
                    )
                    StatusPill(
                        icon = Icons.Default.Bluetooth,
                        label = if (uiState.bleClients > 0) "بلوتوث: ${uiState.bleClients} متصل"
                        else if (uiState.bleAdvertising) "بلوتوث آماده" else "بلوتوث خاموش",
                        active = uiState.bleClients > 0 || uiState.bleAdvertising
                    )
                }

                Text(
                    text = "آدرس اتصال آیفون (روی هات‌اسپات یا وای‌فای مشترک):",
                    fontSize = 13.sp,
                    color = Color(0xFF94A3B8)
                )
                Text(
                    text = "${uiState.localIp}:${uiState.port}",
                    fontSize = 22.sp,
                    fontWeight = FontWeight.ExtraBold,
                    fontFamily = FontFamily.Monospace,
                    color = Color(0xFF38BDF8)
                )
                Text(
                    text = "پنل وب اضطراری در سافاری: http://${uiState.localIp}:${uiState.port}",
                    fontSize = 12.sp,
                    color = Color(0xFF64748B)
                )

                if (qrBitmap != null) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(16.dp))
                            .background(Color.White)
                            .padding(10.dp)
                    ) {
                        Image(
                            bitmap = qrBitmap.asImageBitmap(),
                            contentDescription = "QR Pairing",
                            modifier = Modifier.size(165.dp)
                        )
                    }
                }

                // PIN configuration
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    OutlinedTextField(
                        value = pinInput,
                        onValueChange = { pinInput = it.filter { ch -> ch.isDigit() }.take(8) },
                        label = { Text("رمز اتصال (PIN)") },
                        leadingIcon = { Icon(Icons.Default.Lock, contentDescription = null) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = { BridgeForegroundService.savePin(context, pinInput) },
                        modifier = Modifier.height(54.dp)
                    ) {
                        Icon(Icons.Default.CheckCircle, contentDescription = null)
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("ذخیره")
                    }
                }
            }
        }

        // Active SIM Cards Card
        Card(
            colors = CardDefaults.cardColors(containerColor = Color(0xFF162033)),
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.SimCard, contentDescription = null, tint = Color(0xFF38BDF8))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("سیم‌کارت‌های شناسایی‌شده", fontWeight = FontWeight.Bold, color = Color.White)
                }
                sims.forEach { sim ->
                    Text(
                        text = "• اسلات ${sim.slot + 1}: ${sim.carrier}",
                        color = Color(0xFFCBD5E1),
                        fontSize = 14.sp
                    )
                }
            }
        }

        // Android 8+ Advanced Non-Root Capabilities Card
        Card(
            colors = CardDefaults.cardColors(containerColor = Color(0xFF162033)),
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "قابلیت‌های پیشرفته اندروید ۸+ (بدون روت)",
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
                Text(
                    text = "برای پایداری پس‌زمینه، نمایش آنی شماره تماس‌گیرنده، ارسال کلید DTMF و تقویت صدای دوطرفه مکالمه:",
                    fontSize = 12.sp,
                    color = Color(0xFF94A3B8)
                )

                val activity = context as? ComponentActivity
                OutlinedButton(
                    onClick = {
                        if (activity != null) {
                            CompanionDeviceHelper.requestCompanionAssociation(activity) { sender ->
                                companionChooserLauncher.launch(IntentSenderRequest.Builder(sender).build())
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        if (CompanionDeviceHelper.hasCompanionAssociation(context))
                            "✓ دستگاه همراه (Companion) ثبت شده است"
                        else
                            "ثبت آیفون در CompanionDeviceManager (پایداری پس‌زمینه)"
                    )
                }

                val screeningIntent = remember(permissionsTick) {
                    CompanionDeviceHelper.createCallScreeningRoleIntent(context)
                }
                if (screeningIntent != null) {
                    OutlinedButton(
                        onClick = { roleLauncher.launch(screeningIntent) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("فعال‌سازی تشخیص آنی شماره تماس (Call Screening)")
                    }
                }

                val dialerIntent = remember(permissionsTick) {
                    CompanionDeviceHelper.createDefaultDialerRoleIntent(context)
                }
                if (dialerIntent != null) {
                    OutlinedButton(
                        onClick = { roleLauncher.launch(dialerIntent) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("فعال‌سازی InCallService کامل (کیپد DTMF و انتظار تماس)")
                    }
                }

                if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.Q && !CompanionDeviceHelper.isAccessibilityEnabled()) {
                    OutlinedButton(
                        onClick = {
                            try {
                                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                            } catch (_: Exception) {}
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("تقویت ضبط صدای مکالمه اندروید ۸–۱۰ (Accessibility)")
                    }
                }
            }
        }

        // Live Event Logs
        Card(
            colors = CardDefaults.cardColors(containerColor = Color(0xFF162033)),
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("گزارش زنده رویدادها", fontWeight = FontWeight.Bold, color = Color.White)
                if (uiState.logs.isEmpty()) {
                    Text("هنوز رویدادی ثبت نشده است.", color = Color(0xFF64748B), fontSize = 13.sp)
                } else {
                    uiState.logs.take(15).forEach { logLine ->
                        Text(
                            text = logLine,
                            color = Color(0xFF94A3B8),
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusPill(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    active: Boolean
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(if (active) Color(0xFF0F392B) else Color(0xFF1E293B))
            .padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = if (active) Color(0xFF4ADE80) else Color(0xFF94A3B8),
            modifier = Modifier.size(16.dp)
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = label,
            color = if (active) Color(0xFF86EFAC) else Color(0xFFCBD5E1),
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

private fun isIgnoringBatteryOptimizations(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
    return pm.isIgnoringBatteryOptimizations(context.packageName)
}

private fun requestIgnoreBatteryOptimizations(context: Context) {
    try {
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
        }
        context.startActivity(intent)
    } catch (_: Exception) {
    }
}

private fun generateQrBitmap(content: String, sizePx: Int): Bitmap? {
    return try {
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx)
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.RGB_565)
        for (x in 0 until sizePx) {
            for (y in 0 until sizePx) {
                bmp.setPixel(x, y, if (matrix[x, y]) AndroidColor.BLACK else AndroidColor.WHITE)
            }
        }
        bmp
    } catch (_: Exception) {
        null
    }
}
