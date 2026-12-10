package com.chagro.hspabridge

import android.Manifest
import android.annotation.SuppressLint
import android.app.role.RoleManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.provider.Telephony
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var cardConnectionStatus: LinearLayout
    private lateinit var tvConnectionBadge: TextView
    private lateinit var tvSimCarrier: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvEndpointInfo: TextView
    private lateinit var tvSilentShieldStatus: TextView
    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private lateinit var swPosOnlySilentMode: Switch

    // 4 interactive connection tabs & panels matching POS UI
    private lateinit var btnTabWifi: Button
    private lateinit var btnTabDirectIp: Button
    private lateinit var btnTabUsb: Button
    private lateinit var btnTabBluetooth: Button

    private lateinit var panelWifi: LinearLayout
    private lateinit var panelDirectIp: LinearLayout
    private lateinit var panelUsb: LinearLayout
    private lateinit var panelBluetooth: LinearLayout

    // Mode-specific inputs & live readouts
    private lateinit var etServerUrl: EditText
    private lateinit var etPairingCode: EditText
    private lateinit var tvDirectIpValue: TextView
    private lateinit var tvUsbDetectionInfo: TextView
    private lateinit var tvBluetoothInfo: TextView
    private lateinit var tvLog: TextView

    private var selectedMode = "wifi"
    private var pendingConnectMode: String? = null

    private val executor = Executors.newSingleThreadExecutor()
    private val http = OkHttpClient()
    private val logLines = ArrayDeque<String>()

    private val roleLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        refreshStatusViews()
        appendLog("Updated system role / stealth shield configuration.")
    }

    private val logReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val line = intent?.getStringExtra("line") ?: return
            appendLog(line)
            refreshStatusViews()
        }
    }

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            refreshStatusViews()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        cardConnectionStatus = findViewById(R.id.cardConnectionStatus)
        tvConnectionBadge = findViewById(R.id.tvConnectionBadge)
        tvSimCarrier = findViewById(R.id.tvSimCarrier)
        tvStatus = findViewById(R.id.tvConnectionStatus)
        tvEndpointInfo = findViewById(R.id.tvEndpointInfo)
        tvSilentShieldStatus = findViewById(R.id.tvSilentShieldStatus)
        swPosOnlySilentMode = findViewById(R.id.swPosOnlySilentMode)

        btnTabWifi = findViewById(R.id.btnTabWifi)
        btnTabDirectIp = findViewById(R.id.btnTabDirectIp)
        btnTabUsb = findViewById(R.id.btnTabUsb)
        btnTabBluetooth = findViewById(R.id.btnTabBluetooth)

        panelWifi = findViewById(R.id.panelWifi)
        panelDirectIp = findViewById(R.id.panelDirectIp)
        panelUsb = findViewById(R.id.panelUsb)
        panelBluetooth = findViewById(R.id.panelBluetooth)

        etServerUrl = findViewById(R.id.etServerUrl)
        etPairingCode = findViewById(R.id.etPairingCode)
        tvDirectIpValue = findViewById(R.id.tvDirectIpValue)
        tvUsbDetectionInfo = findViewById(R.id.tvUsbDetectionInfo)
        tvBluetoothInfo = findViewById(R.id.tvBluetoothInfo)
        tvLog = findViewById(R.id.tvActivityLog)

        val prefs = getSharedPreferences("agro_bridge", MODE_PRIVATE)
        etServerUrl.setText(prefs.getString("serverUrl", ""))
        selectedMode = prefs.getString("transport", "wifi") ?: "wifi"
        swPosOnlySilentMode.isChecked = prefs.getBoolean("posOnlySilentMode", true)

        // Interactive 4-Tab Switching
        btnTabWifi.setOnClickListener { selectConnectionMode("wifi") }
        btnTabDirectIp.setOnClickListener { selectConnectionMode("ip") }
        btnTabUsb.setOnClickListener { selectConnectionMode("usb") }
        btnTabBluetooth.setOnClickListener { selectConnectionMode("bluetooth") }

        // Mode 1: Wi-Fi / Server
        findViewById<Button>(R.id.btnPastePairing).setOnClickListener { pastePairingFromClipboard() }
        findViewById<Button>(R.id.btnConnectWifi).setOnClickListener { pairAndConnectWifi() }

        // Mode 2: Direct IP
        findViewById<Button>(R.id.btnCopyDirectIp).setOnClickListener {
            val ip = HspaBridgeService.getLocalIpv4Address().ifBlank { "192.168.1.100" }
            copyTextToClipboard("Phone IP", ip)
            appendLog("Copied Phone IP: $ip (Port 8765)")
        }
        findViewById<Button>(R.id.btnConnectDirectIp).setOnClickListener { startDirectIpBridge() }

        // Mode 3: USB Cable
        findViewById<Button>(R.id.btnCopyAdbCmd).setOnClickListener {
            copyTextToClipboard("ADB Forward", "adb forward tcp:8765 tcp:8765")
            appendLog("Copied ADB command: adb forward tcp:8765 tcp:8765")
        }
        findViewById<Button>(R.id.btnOpenUsbTethering).setOnClickListener { openUsbTetheringSettings() }
        findViewById<Button>(R.id.btnConnectUsb).setOnClickListener { startUsbCableBridge() }

        // Mode 4: Bluetooth
        findViewById<Button>(R.id.btnBtDiscoverable).setOnClickListener { makeBluetoothDiscoverable() }
        findViewById<Button>(R.id.btnOpenBtSettings).setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            } catch (_: Exception) {
            }
        }
        findViewById<Button>(R.id.btnConnectBluetooth).setOnClickListener { startBluetoothBridge() }

        // Global Silent Mode & Permissions
        swPosOnlySilentMode.setOnCheckedChangeListener { _, isChecked ->
            HspaBridgeService.setSilentModePreference(this, isChecked)
            appendLog(
                if (isChecked) "POS-Only Silent Mode ON (suppressing phone SMS/Call alerts while connected)"
                else "POS-Only Silent Mode OFF (phone alerts enabled normally)"
            )
            refreshStatusViews()
        }

        findViewById<Button>(R.id.btnSetDefaultSms).setOnClickListener {
            requestRoleOrIntent(RoleManager.ROLE_SMS) {
                Intent(Telephony.Sms.Intents.ACTION_CHANGE_DEFAULT)
                    .putExtra(Telephony.Sms.Intents.EXTRA_PACKAGE_NAME, packageName)
            }
        }

        findViewById<Button>(R.id.btnSetCallScreening).setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                requestRoleOrIntent(RoleManager.ROLE_CALL_SCREENING) {
                    Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)
                }
            } else {
                appendLog("Call Screening role requires Android 10+; using DND/Notification Shield.")
            }
        }

        findViewById<Button>(R.id.btnSetSilentDialer).setOnClickListener {
            requestRoleOrIntent(RoleManager.ROLE_DIALER) {
                @Suppress("DEPRECATION")
                Intent(TelecomManager.ACTION_CHANGE_DEFAULT_DIALER)
                    .putExtra(TelecomManager.EXTRA_CHANGE_DEFAULT_DIALER_PACKAGE_NAME, packageName)
            }
        }

        findViewById<Button>(R.id.btnNotificationShield).setOnClickListener {
            if (!AgroNotificationBlockerService.isConnected) {
                roleLauncher.launch(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            } else if (!HspaBridgeService.isDndAccessGranted(this)) {
                roleLauncher.launch(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
            } else {
                appendLog("Notification Shield & Do Not Disturb Policy Access already enabled.")
            }
        }

        findViewById<Button>(R.id.btnGrantPermissions).setOnClickListener {
            requestAllBridgePermissions()
        }

        findViewById<Button>(R.id.btnStopBridge).setOnClickListener {
            startService(Intent(this, HspaBridgeService::class.java).apply {
                action = HspaBridgeService.ACTION_STOP
            })
            appendLog("Bridge disconnected and stopped.")
            refreshStatusViews()
        }

        selectConnectionMode(selectedMode)
        refreshStatusViews()
    }

    private fun selectConnectionMode(mode: String) {
        selectedMode = mode
        getSharedPreferences("agro_bridge", MODE_PRIVATE)
            .edit()
            .putString("transport", mode)
            .apply()

        val activeBg = ColorStateList.valueOf(Color.parseColor("#FFFFFF"))
        val inactiveBg = ColorStateList.valueOf(Color.parseColor("#F1F5F9"))
        val activeTxt = Color.parseColor("#059669")
        val inactiveTxt = Color.parseColor("#475569")

        val tabs = listOf(
            "wifi" to btnTabWifi,
            "ip" to btnTabDirectIp,
            "usb" to btnTabUsb,
            "bluetooth" to btnTabBluetooth
        )
        for ((key, btn) in tabs) {
            val active = key == mode
            btn.backgroundTintList = if (active) activeBg else inactiveBg
            btn.setTextColor(if (active) activeTxt else inactiveTxt)
        }

        panelWifi.visibility = if (mode == "wifi") View.VISIBLE else View.GONE
        panelDirectIp.visibility = if (mode == "ip") View.VISIBLE else View.GONE
        panelUsb.visibility = if (mode == "usb") View.VISIBLE else View.GONE
        panelBluetooth.visibility = if (mode == "bluetooth") View.VISIBLE else View.GONE

        refreshStatusViews()
    }

    private fun pastePairingFromClipboard() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val clip = cm.primaryClip?.getItemAt(0)?.text?.toString()?.trim()
        if (clip.isNullOrBlank()) {
            appendLog("Clipboard is empty.")
            return
        }
        try {
            if (clip.startsWith("{")) {
                val obj = JSONObject(clip)
                val url = obj.optString("serverUrl", "")
                val code = obj.optString("pairingCode", "")
                if (url.isNotBlank()) etServerUrl.setText(url)
                if (code.isNotBlank()) etPairingCode.setText(code)
                appendLog("Pasted POS Server URL & Pairing Code.")
                return
            }
        } catch (_: Exception) {
        }
        if (clip.startsWith("http://") || clip.startsWith("https://")) {
            etServerUrl.setText(clip)
            appendLog("Pasted POS Server URL.")
        } else if (clip.all { it.isDigit() } && clip.length in 4..8) {
            etPairingCode.setText(clip)
            appendLog("Pasted Pairing Code.")
        } else {
            appendLog("Copied text is neither a POS URL nor a 6-digit code.")
        }
    }

    private fun pairAndConnectWifi() {
        if (!hasRequiredRuntimePermissions(includeBluetooth = false)) {
            pendingConnectMode = "wifi"
            requestAllBridgePermissions()
            appendLog("Allow SMS & Phone permissions to continue Wi-Fi connection...")
            return
        }
        val rawUrl = etServerUrl.text.toString().trim().trimEnd('/')
        val code = etPairingCode.text.toString().trim()

        if (rawUrl.isBlank()) {
            appendLog("Enter POS Server URL (from POS -> Wi-Fi / Server tab).")
            return
        }

        val prefs = getSharedPreferences("agro_bridge", MODE_PRIVATE)
        val savedToken = prefs.getString("deviceToken", "") ?: ""
        val savedUrl = prefs.getString("serverUrl", "") ?: ""

        // If already paired to the exact same POS URL and user didn't enter a new code, reconnect directly
        if (code.isBlank() && savedToken.isNotBlank() && savedUrl == rawUrl) {
            prefs.edit().putString("transport", "wifi").apply()
            startForegroundBridgeService("wifi")
            appendLog("Reconnecting to paired POS Server $rawUrl...")
            return
        }

        if (code.isBlank()) {
            appendLog("Enter the 6-digit Pairing Code generated in POS -> Wi-Fi / Server.")
            return
        }

        appendLog("Pairing over Wi-Fi / Server with $rawUrl...")
        executor.execute {
            try {
                val tm = getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
                val payload = JSONObject()
                    .put("pairingCode", code)
                    .put("deviceName", "${Build.MANUFACTURER} ${Build.MODEL}")
                    .put("model", Build.MODEL)
                    .put("manufacturer", Build.MANUFACTURER)
                    .put("androidVersion", Build.VERSION.RELEASE)
                    .put("operatorName", tm?.networkOperatorName ?: "Android SIM")
                    .put("simStatus", "READY")
                    .put("localIp", HspaBridgeService.getLocalIpv4Address())
                    .put("localPort", 8765)
                    .put("transport", "wifi")
                    .put("appVersion", "1.1.0")

                val req = Request.Builder()
                    .url("$rawUrl/api/android-bridge/device/pair")
                    .post(payload.toString().toRequestBody("application/json".toMediaType()))
                    .build()

                http.newCall(req).execute().use { resp ->
                    val text = resp.body?.string() ?: "{}"
                    val json = JSONObject(text)
                    if (!resp.isSuccessful || !json.optBoolean("ok", false)) {
                        val err = json.optString("error", "Pairing failed (${resp.code})")
                        runOnUiThread { appendLog("ERROR: $err") }
                        return@execute
                    }
                    val token = json.getString("deviceToken")
                    prefs.edit()
                        .putString("serverUrl", rawUrl)
                        .putString("deviceToken", token)
                        .putString("transport", "wifi")
                        .apply()

                    runOnUiThread {
                        appendLog("Paired! Connecting Wi-Fi Relay...")
                        startForegroundBridgeService("wifi")
                        refreshStatusViews()
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { appendLog("Pair error: ${e.message}") }
            }
        }
    }

    private fun startDirectIpBridge() {
        if (!hasRequiredRuntimePermissions(includeBluetooth = false)) {
            pendingConnectMode = "ip"
            requestAllBridgePermissions()
            appendLog("Allow SMS & Phone permissions to start Direct IP Bridge...")
            return
        }
        val ip = HspaBridgeService.getLocalIpv4Address()
        if (ip.isBlank()) {
            appendLog("Connect phone to Wi-Fi first so POS can reach this phone's IP.")
        } else {
            appendLog("Starting Direct IP server on ws://$ip:8765 — tap Connect in POS -> Direct IP.")
        }
        getSharedPreferences("agro_bridge", MODE_PRIVATE).edit().putString("transport", "ip").apply()
        startForegroundBridgeService("ip")
        refreshStatusViews()
    }

    private fun startUsbCableBridge() {
        if (!hasRequiredRuntimePermissions(includeBluetooth = false)) {
            pendingConnectMode = "usb"
            requestAllBridgePermissions()
            appendLog("Allow SMS & Phone permissions to start USB Cable Bridge...")
            return
        }
        val plugged = HspaBridgeService.isUsbCablePlugged(this)
        val usbIp = HspaBridgeService.getUsbTetheringIpv4Address()
        if (!plugged && usbIp.isBlank()) {
            appendLog("Plug USB cable into POS PC (or enable USB Tethering) and click Connect USB in POS.")
        } else {
            appendLog("USB Bridge started! Connect from POS -> USB Cable tab.")
        }
        getSharedPreferences("agro_bridge", MODE_PRIVATE).edit().putString("transport", "usb").apply()
        startForegroundBridgeService("usb")
        refreshStatusViews()
    }

    @SuppressLint("MissingPermission")
    private fun startBluetoothBridge() {
        if (!hasRequiredRuntimePermissions(includeBluetooth = true)) {
            pendingConnectMode = "bluetooth"
            requestAllBridgePermissions()
            appendLog("Allow Bluetooth, SMS & Phone permissions to start Bluetooth Bridge...")
            return
        }
        val bm = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = bm?.adapter
        if (adapter == null) {
            appendLog("Bluetooth hardware not available on this device.")
            return
        }
        if (!adapter.isEnabled) {
            appendLog("Bluetooth is OFF — prompting to turn ON Bluetooth...")
            try {
                startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            } catch (_: Exception) {
            }
            return
        }
        getSharedPreferences("agro_bridge", MODE_PRIVATE).edit().putString("transport", "bluetooth").apply()
        startForegroundBridgeService("bluetooth")
        appendLog("Bluetooth SPP (AgroPOS-HSPA-Bridge) & BLE GATT started. Pair or Connect in POS -> Bluetooth.")
        refreshStatusViews()
    }

    @SuppressLint("MissingPermission")
    private fun makeBluetoothDiscoverable() {
        if (!hasRequiredRuntimePermissions(includeBluetooth = true)) {
            requestAllBridgePermissions()
            return
        }
        try {
            val i = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).apply {
                putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300)
            }
            startActivity(i)
            appendLog("Phone set visible on Bluetooth for 5 minutes.")
        } catch (e: Exception) {
            appendLog("Could not set discoverable: ${e.message}")
        }
    }

    private fun openUsbTetheringSettings() {
        val candidates = listOf(
            Intent("android.settings.TETHER_SETTINGS"),
            Intent(Settings.ACTION_WIRELESS_SETTINGS)
        )
        for (i in candidates) {
            try {
                startActivity(i)
                return
            } catch (_: Exception) {
            }
        }
        appendLog("Open Android Settings -> Hotspot & tethering -> Turn on USB tethering.")
    }

    private fun copyTextToClipboard(label: String, value: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText(label, value))
    }

    private fun startForegroundBridgeService(mode: String) {
        val intent = Intent(this, HspaBridgeService::class.java).apply {
            action = HspaBridgeService.ACTION_START
            putExtra("transport", mode)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun requestRoleOrIntent(roleName: String, fallbackIntent: () -> Intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val rm = getSystemService(RoleManager::class.java)
            if (rm != null && rm.isRoleAvailable(roleName) && !rm.isRoleHeld(roleName)) {
                roleLauncher.launch(rm.createRequestRoleIntent(roleName))
                return
            }
        }
        try {
            roleLauncher.launch(fallbackIntent())
        } catch (_: Exception) {
            appendLog("Open Android Settings -> Default Apps to configure this role.")
        }
    }

    override fun onResume() {
        super.onResume()
        val flags = if (Build.VERSION.SDK_INT >= 33) Context.RECEIVER_NOT_EXPORTED else 0
        registerReceiver(logReceiver, IntentFilter(HspaBridgeService.BROADCAST_LOG), flags)
        registerReceiver(stateReceiver, IntentFilter(HspaBridgeService.BROADCAST_STATE), flags)
        refreshStatusViews()
    }

    override fun onPause() {
        try {
            unregisterReceiver(logReceiver)
        } catch (_: Exception) {
        }
        try {
            unregisterReceiver(stateReceiver)
        } catch (_: Exception) {
        }
        super.onPause()
    }

    private fun hasRequiredRuntimePermissions(includeBluetooth: Boolean): Boolean {
        val required = mutableListOf(
            Manifest.permission.SEND_SMS,
            Manifest.permission.RECEIVE_SMS,
            Manifest.permission.READ_SMS,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.CALL_PHONE
        )
        if (includeBluetooth && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            required.add(Manifest.permission.BLUETOOTH_CONNECT)
            required.add(Manifest.permission.BLUETOOTH_ADVERTISE)
        }
        return required.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestAllBridgePermissions() {
        val perms = mutableListOf(
            Manifest.permission.SEND_SMS,
            Manifest.permission.RECEIVE_SMS,
            Manifest.permission.READ_SMS,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.ANSWER_PHONE_CALLS
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
            perms.add(Manifest.permission.BLUETOOTH_ADVERTISE)
            perms.add(Manifest.permission.BLUETOOTH_SCAN)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            appendLog("All required SMS, Call, and Bluetooth permissions already granted.")
        } else {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 2001)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 2001) {
            refreshStatusViews()
            val mode = pendingConnectMode
            pendingConnectMode = null
            if (mode != null && hasRequiredRuntimePermissions(includeBluetooth = mode == "bluetooth")) {
                when (mode) {
                    "wifi" -> pairAndConnectWifi()
                    "ip" -> startDirectIpBridge()
                    "usb" -> startUsbCableBridge()
                    "bluetooth" -> startBluetoothBridge()
                }
            } else {
                appendLog("Permissions updated.")
            }
        }
    }

    @SuppressLint("SetTextI18n", "MissingPermission")
    private fun refreshStatusViews() {
        val ip = HspaBridgeService.getLocalIpv4Address().ifBlank { "No Wi-Fi" }
        val usbIp = HspaBridgeService.getUsbTetheringIpv4Address()
        val usbPlugged = HspaBridgeService.isUsbCablePlugged(this)

        val tm = getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        val carrier = tm?.networkOperatorName?.takeIf { it.isNotBlank() } ?: "SIM Ready"
        tvSimCarrier.text = carrier

        // Connection Badge & Card Colors
        when (HspaBridgeService.currentConnectionState) {
            HspaBridgeService.CONN_CONNECTED -> {
                cardConnectionStatus.setBackgroundColor(Color.parseColor("#ECFDF5"))
                tvConnectionBadge.setBackgroundColor(Color.parseColor("#059669"))
                tvConnectionBadge.setTextColor(Color.WHITE)
                tvConnectionBadge.text = if (HspaBridgeService.posActivelyConnected) {
                    "CONNECTED · POS ACTIVE"
                } else {
                    "CONNECTED"
                }
            }
            HspaBridgeService.CONN_WAITING, HspaBridgeService.CONN_CONNECTING -> {
                cardConnectionStatus.setBackgroundColor(Color.parseColor("#EFF6FF"))
                tvConnectionBadge.setBackgroundColor(Color.parseColor("#2563EB"))
                tvConnectionBadge.setTextColor(Color.WHITE)
                tvConnectionBadge.text = "READY / WAITING FOR POS"
            }
            else -> {
                cardConnectionStatus.setBackgroundColor(Color.parseColor("#FFFFFF"))
                tvConnectionBadge.setBackgroundColor(Color.parseColor("#E2E8F0"))
                tvConnectionBadge.setTextColor(Color.parseColor("#334155"))
                tvConnectionBadge.text = "NOT CONNECTED"
            }
        }

        tvStatus.text = HspaBridgeService.latestStatusText
        tvEndpointInfo.text =
            "Wi-Fi IP: ${if (ip == "No Wi-Fi") "No Wi-Fi" else "$ip:8765"} | " +
            "USB: ${if (usbPlugged) "Plugged" else "Unplugged"}"

        // Update Direct IP panel
        tvDirectIpValue.text = if (ip == "No Wi-Fi") {
            "Connect to Wi-Fi (Port 8765)"
        } else {
            "IP: $ip  |  Port: 8765"
        }

        // Update USB panel
        tvUsbDetectionInfo.text =
            "USB Cable: ${if (usbPlugged) "CONNECTED TO PC" else "Not Detected"}\n" +
            "ADB Forward: adb forward tcp:8765 tcp:8765 -> 127.0.0.1:8765\n" +
            "USB Tethering IP: ${usbIp.ifBlank { "Turn on USB Tethering if not using ADB" }}"

        // Update Bluetooth panel
        val bm = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = bm?.adapter
        val btState = when {
            adapter == null -> "Unavailable"
            !adapter.isEnabled -> "OFF (Tap Start to enable)"
            else -> "ON (${Build.MODEL} · SPP: AgroPOS-HSPA-Bridge)"
        }
        tvBluetoothInfo.text =
            "Bluetooth: $btState\n" +
            "BLE UART UUID: 6E400001-B5A3-F393-E0A9-E50E24DCCA9E"

        // Update Silent Shield summary
        val smsSilent = HspaBridgeService.isDefaultSmsApp(this)
        val callScreen = HspaBridgeService.isCallScreeningHeld(this)
        val dialerSilent = HspaBridgeService.isDefaultDialer(this)
        val notifShield = AgroNotificationBlockerService.isConnected
        val dndOk = HspaBridgeService.isDndAccessGranted(this)

        tvSilentShieldStatus.text =
            "Silent SMS App: ${if (smsSilent) "ON" else "Tap 'Silent SMS Role'"} | " +
            "Call Screening: ${if (callScreen) "ON" else "Tap 'Silent Calls Role'}\n" +
            "Hide Call Screen: ${if (dialerSilent) "ON" else "Optional"} | " +
            "Notif Shield: ${if (notifShield) "ON" else "Optional"} | DND Mute: ${if (dndOk) "ON" else "Off"}"
    }

    private fun appendLog(line: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        logLines.addFirst("[$time] $line")
        while (logLines.size > 40) logLines.removeLast()
        tvLog.text = logLines.joinToString("\n")
    }
}
