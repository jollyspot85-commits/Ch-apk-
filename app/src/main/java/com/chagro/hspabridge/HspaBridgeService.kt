package com.chagro.hspabridge

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.role.RoleManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.provider.Telephony
import android.telecom.TelecomManager
import android.telephony.SmsManager
import android.telephony.TelephonyManager
import androidx.core.app.NotificationCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class HspaBridgeService : Service() {

    companion object {
        const val ACTION_START = "com.chagro.hspabridge.START"
        const val ACTION_STOP = "com.chagro.hspabridge.STOP"
        const val ACTION_INCOMING_SMS = "com.chagro.hspabridge.INCOMING_SMS"
        const val ACTION_PHONE_STATE = "com.chagro.hspabridge.PHONE_STATE"
        const val ACTION_INCALL_STATE = "com.chagro.hspabridge.INCALL_STATE"
        const val ACTION_SCREENED_CALL = "com.chagro.hspabridge.SCREENED_CALL"
        const val ACTION_SET_SILENT_MODE = "com.chagro.hspabridge.SET_SILENT_MODE"
        const val BROADCAST_LOG = "com.chagro.hspabridge.LOG"
        const val BROADCAST_STATE = "com.chagro.hspabridge.STATE"

        const val CONN_STOPPED = "STOPPED"
        const val CONN_CONNECTING = "CONNECTING"
        const val CONN_WAITING = "WAITING"
        const val CONN_CONNECTED = "CONNECTED"

        @Volatile
        var isRunning = false
            private set

        @Volatile
        var posOnlySilentMode = true
            private set

        @Volatile
        var posActivelyConnected = false
            private set

        @Volatile
        var currentConnectionState = CONN_STOPPED
            private set

        @Volatile
        var activeTransportMode = "wifi"
            private set

        @Volatile
        var latestStatusText = "Not Connected"
            private set

        /**
         * Returns true ONLY when the bridge service is running, an active POS client is connected,
         * and POS-Only Silent Mode is ON — so incoming SMS & calls show ONLY in the POS.
         */
        fun shouldSuppressAndroidAlerts(): Boolean {
            return isRunning && posOnlySilentMode && posActivelyConnected
        }

        fun setSilentModePreference(context: Context, enabled: Boolean) {
            posOnlySilentMode = enabled
            context.getSharedPreferences("agro_bridge", MODE_PRIVATE)
                .edit()
                .putBoolean("posOnlySilentMode", enabled)
                .apply()
            if (isRunning) {
                context.startService(
                    Intent(context, HspaBridgeService::class.java).apply {
                        action = ACTION_SET_SILENT_MODE
                        putExtra("enabled", enabled)
                    }
                )
            }
        }

        fun notifyIncomingSms(context: Context, phone: String, text: String, timestampMs: Long) {
            if (!isRunning) return
            val i = Intent(context, HspaBridgeService::class.java).apply {
                action = ACTION_INCOMING_SMS
                putExtra("phone", phone)
                putExtra("text", text)
                putExtra("timestampMs", timestampMs)
            }
            context.startService(i)
        }

        fun notifyPhoneStateChanged(context: Context, phoneState: String, incomingPhone: String?) {
            if (!isRunning) return
            val i = Intent(context, HspaBridgeService::class.java).apply {
                action = ACTION_PHONE_STATE
                putExtra("phoneState", phoneState)
                putExtra("incomingPhone", incomingPhone ?: "")
            }
            context.startService(i)
        }

        fun notifyIncomingCallFromScreening(context: Context, incomingPhone: String) {
            if (!isRunning) return
            val i = Intent(context, HspaBridgeService::class.java).apply {
                action = ACTION_SCREENED_CALL
                putExtra("incomingPhone", incomingPhone)
            }
            context.startService(i)
        }

        fun notifyInCallState(context: Context, state: String, incomingPhone: String) {
            if (!isRunning) return
            val i = Intent(context, HspaBridgeService::class.java).apply {
                action = ACTION_INCALL_STATE
                putExtra("state", state)
                putExtra("incomingPhone", incomingPhone)
            }
            context.startService(i)
        }

        fun isDefaultSmsApp(context: Context): Boolean {
            return try {
                Telephony.Sms.getDefaultSmsPackage(context) == context.packageName
            } catch (_: Exception) {
                false
            }
        }

        fun isDefaultDialer(context: Context): Boolean {
            return try {
                val tm = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
                tm?.defaultDialerPackage == context.packageName
            } catch (_: Exception) {
                false
            }
        }

        fun isCallScreeningHeld(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
            return try {
                val rm = context.getSystemService(RoleManager::class.java)
                rm?.isRoleHeld(RoleManager.ROLE_CALL_SCREENING) == true
            } catch (_: Exception) {
                false
            }
        }

        fun isDndAccessGranted(context: Context): Boolean {
            val nm = context.getSystemService(NotificationManager::class.java)
            return nm?.isNotificationPolicyAccessGranted == true
        }

        fun isUsbCablePlugged(context: Context): Boolean {
            return try {
                val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                val plugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1) ?: -1
                plugged == BatteryManager.BATTERY_PLUGGED_USB
            } catch (_: Exception) {
                false
            }
        }

        fun getUsbTetheringIpv4Address(): String {
            try {
                val interfaces = NetworkInterface.getNetworkInterfaces()
                while (interfaces.hasMoreElements()) {
                    val iface = interfaces.nextElement()
                    if (!iface.isUp || iface.isLoopback) continue
                    val name = iface.name.lowercase(Locale.US)
                    if (name.contains("usb") || name.contains("rndis")) {
                        val addrs = iface.inetAddresses
                        while (addrs.hasMoreElements()) {
                            val addr = addrs.nextElement()
                            if (addr is Inet4Address && !addr.isLoopbackAddress) {
                                return addr.hostAddress ?: ""
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            }
            return ""
        }

        fun getLocalIpv4Address(): String {
            try {
                val interfaces = NetworkInterface.getNetworkInterfaces()
                while (interfaces.hasMoreElements()) {
                    val iface = interfaces.nextElement()
                    if (!iface.isUp || iface.isLoopback) continue
                    val name = iface.name.lowercase(Locale.US)
                    if (name.contains("usb") || name.contains("rndis")) continue
                    val addrs = iface.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            return addr.hostAddress ?: ""
                        }
                    }
                }
            } catch (_: Exception) {
            }
            return ""
        }
    }

    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
    private val worker = Executors.newCachedThreadPool()

    private var ws: WebSocket? = null
    private var localServer: LocalHttpWsServer? = null
    private var bluetoothServer: BluetoothBridgeServer? = null

    private var serverUrl = ""
    private var deviceToken = ""
    private var transport = "wifi"
    private var callerIdEnabled = true
    private var lastCallState = TelephonyManager.CALL_STATE_IDLE
    private var activeCallPhone = ""
    private var lastRingingEmittedAtMs = 0L

    @Volatile
    private var relayWsOpen = false
    @Volatile
    private var relayPosClientOnline = false

    private var audioSilencedByBridge = false
    private var savedRingerMode = AudioManager.RINGER_MODE_NORMAL

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val prefs = getSharedPreferences("agro_bridge", MODE_PRIVATE)
        posOnlySilentMode = prefs.getBoolean("posOnlySilentMode", true)
        transport = prefs.getString("transport", "wifi") ?: "wifi"
        activeTransportMode = transport

        createNotificationChannel()
        startForeground(1001, buildNotification("AgroPOS HSPA Bridge starting..."))
        isRunning = true

        localServer = LocalHttpWsServer(
            port = 8765,
            onCommand = { type, cmdId, payload -> executeCommandSync(type, cmdId, payload) },
            getStatusSnapshot = { buildTelemetryJson() },
            onLog = { emitLog(it) },
            onClientCountChanged = { refreshPosConnectionAndSilencing() }
        ).also { it.start() }

        bluetoothServer = BluetoothBridgeServer(
            context = this,
            onCommand = { type, cmdId, payload -> executeCommandSync(type, cmdId, payload) },
            getStatusSnapshot = { buildTelemetryJson() },
            onLog = { emitLog(it) },
            onClientCountChanged = { refreshPosConnectionAndSilencing() }
        ).also { it.start() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                restorePhoneAudioIfSilenced()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val prefs = getSharedPreferences("agro_bridge", MODE_PRIVATE)
                serverUrl = prefs.getString("serverUrl", "") ?: ""
                deviceToken = prefs.getString("deviceToken", "") ?: ""
                transport = intent.getStringExtra("transport")
                    ?: prefs.getString("transport", "wifi")
                    ?: "wifi"
                activeTransportMode = transport
                posOnlySilentMode = prefs.getBoolean("posOnlySilentMode", true)

                if (transport == "wifi") {
                    connectRelayWebSocket()
                } else {
                    try {
                        ws?.close(1000, "Switched to $transport")
                    } catch (_: Exception) {
                    }
                    ws = null
                    relayWsOpen = false
                    relayPosClientOnline = false
                    // Restart Bluetooth adapter servers cleanly if user specifically tapped Bluetooth
                    if (transport == "bluetooth") {
                        bluetoothServer?.stop()
                        bluetoothServer?.start()
                    }
                }
                refreshPosConnectionAndSilencing()
            }
            ACTION_SET_SILENT_MODE -> {
                posOnlySilentMode = intent.getBooleanExtra("enabled", true)
                refreshPosConnectionAndSilencing()
                pushTelemetrySnapshot()
            }
            ACTION_INCOMING_SMS -> {
                val phone = intent.getStringExtra("phone") ?: "Unknown"
                val text = intent.getStringExtra("text") ?: ""
                val ts = intent.getLongExtra("timestampMs", System.currentTimeMillis())
                val envelope = JSONObject()
                    .put("event", "sms:incoming")
                    .put(
                        "data",
                        JSONObject()
                            .put("id", "and-sms-$ts-${phone.hashCode()}")
                            .put("phone", phone)
                            .put("text", text)
                            .put("timestamp", isoNow(ts))
                    )
                emitLog("Incoming SMS routed to POS from $phone: ${text.take(40)}")
                dispatchOutgoingEvent(envelope)
            }
            ACTION_SCREENED_CALL -> {
                val phone = intent.getStringExtra("incomingPhone") ?: ""
                emitIncomingRinging(phone, "Screened call routed silently to POS")
            }
            ACTION_INCALL_STATE -> {
                val state = intent.getStringExtra("state") ?: ""
                val phone = intent.getStringExtra("incomingPhone") ?: ""
                when (state) {
                    "ringing_incoming" -> emitIncomingRinging(phone, "Incoming SIM Call (Phone Silenced)")
                    "active" -> {
                        lastCallState = TelephonyManager.CALL_STATE_OFFHOOK
                        if (phone.isNotBlank()) activeCallPhone = phone
                        dispatchOutgoingEvent(
                            JSONObject().put("event", "call:event").put(
                                "data",
                                JSONObject()
                                    .put("status", "active")
                                    .put("direction", "incoming")
                                    .put("phone", activeCallPhone.ifBlank { "Connected Call" })
                                    .put("detail", "Voice call active on Android")
                                    .put("timestamp", isoNow())
                            )
                        )
                    }
                    "ended" -> {
                        if (lastCallState != TelephonyManager.CALL_STATE_IDLE) {
                            lastCallState = TelephonyManager.CALL_STATE_IDLE
                            val endedNum = activeCallPhone.ifBlank { phone.ifBlank { "Unknown" } }
                            activeCallPhone = ""
                            dispatchOutgoingEvent(
                                JSONObject().put("event", "call:event").put(
                                    "data",
                                    JSONObject()
                                        .put("status", "ended")
                                        .put("direction", "incoming")
                                        .put("phone", endedNum)
                                        .put("detail", "Call ended")
                                        .put("timestamp", isoNow())
                                )
                            )
                        }
                    }
                }
            }
            ACTION_PHONE_STATE -> {
                val rawState = intent.getStringExtra("phoneState") ?: ""
                val phone = intent.getStringExtra("incomingPhone") ?: ""
                handlePhoneStateTransition(rawState, phone)
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        posActivelyConnected = false
        relayWsOpen = false
        relayPosClientOnline = false
        currentConnectionState = CONN_STOPPED
        latestStatusText = "Not Connected"
        restorePhoneAudioIfSilenced()
        try {
            ws?.close(1000, "Stopped")
        } catch (_: Exception) {
        }
        localServer?.stop()
        bluetoothServer?.stop()
        broadcastState()
        super.onDestroy()
    }

    private fun refreshPosConnectionAndSilencing() {
        val localConnected = localServer?.hasConnectedClient() == true
        val btConnected = bluetoothServer?.hasConnectedClient() == true
        val relayActive = relayWsOpen && relayPosClientOnline
        val anyPosConnected = relayActive || localConnected || btConnected
        posActivelyConnected = anyPosConnected

        val nextConnState: String
        val statusMsg: String

        when {
            !isRunning -> {
                nextConnState = CONN_STOPPED
                statusMsg = "Not Connected"
            }
            localConnected && transport == "usb" -> {
                nextConnState = CONN_CONNECTED
                statusMsg = "CONNECTED via USB Cable (POS Linked)"
            }
            localConnected -> {
                nextConnState = CONN_CONNECTED
                statusMsg = "CONNECTED via Direct IP (POS Linked)"
            }
            btConnected -> {
                nextConnState = CONN_CONNECTED
                statusMsg = "CONNECTED via Bluetooth (POS Linked)"
            }
            relayWsOpen && relayPosClientOnline -> {
                nextConnState = CONN_CONNECTED
                statusMsg = "CONNECTED via Wi-Fi / Server (POS Active)"
            }
            relayWsOpen -> {
                nextConnState = CONN_CONNECTED
                statusMsg = "CONNECTED to POS Server Relay"
            }
            transport == "wifi" -> {
                nextConnState = CONN_CONNECTING
                statusMsg = if (serverUrl.isBlank()) "Waiting for POS URL & Pairing Code" else "Connecting to POS Server..."
            }
            transport == "ip" -> {
                nextConnState = CONN_WAITING
                val ip = getLocalIpv4Address().ifBlank { "No Wi-Fi" }
                statusMsg = "Direct IP Ready on ws://$ip:8765 — Click Connect in POS"
            }
            transport == "usb" -> {
                nextConnState = CONN_WAITING
                val usbIp = getUsbTetheringIpv4Address()
                statusMsg = if (usbIp.isNotBlank()) {
                    "USB Ready (ADB 127.0.0.1:8765 or USB $usbIp:8765)"
                } else {
                    "USB Bridge Ready on 127.0.0.1:8765 (Waiting for POS)"
                }
            }
            transport == "bluetooth" -> {
                nextConnState = CONN_WAITING
                statusMsg = "Bluetooth SPP/BLE Advertising — Pair & Connect in POS"
            }
            else -> {
                nextConnState = CONN_WAITING
                statusMsg = "Bridge Ready"
            }
        }

        currentConnectionState = nextConnState
        latestStatusText = statusMsg
        getSystemService(NotificationManager::class.java)?.notify(1001, buildNotification(statusMsg))

        if (shouldSuppressAndroidAlerts()) {
            applyPhoneSilencingIfNeeded()
        } else {
            restorePhoneAudioIfSilenced()
        }
        broadcastState()
    }

    private fun broadcastState() {
        sendBroadcast(
            Intent(BROADCAST_STATE)
                .putExtra("connectionState", currentConnectionState)
                .putExtra("transport", activeTransportMode)
                .putExtra("statusText", latestStatusText)
                .putExtra("posActivelyConnected", posActivelyConnected)
                .setPackage(packageName)
        )
    }

    private fun applyPhoneSilencingIfNeeded() {
        if (audioSilencedByBridge) return
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val nm = getSystemService(NotificationManager::class.java)
        try {
            savedRingerMode = am.ringerMode
            if (nm?.isNotificationPolicyAccessGranted == true) {
                am.ringerMode = AudioManager.RINGER_MODE_SILENT
                audioSilencedByBridge = true
                emitLog("Phone ringer silenced (POS-Only Silent Mode active)")
            } else if (savedRingerMode == AudioManager.RINGER_MODE_NORMAL) {
                am.ringerMode = AudioManager.RINGER_MODE_VIBRATE
                audioSilencedByBridge = true
            }
        } catch (_: Exception) {
        }
    }

    private fun restorePhoneAudioIfSilenced() {
        if (!audioSilencedByBridge) return
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val nm = getSystemService(NotificationManager::class.java)
        try {
            if (savedRingerMode != AudioManager.RINGER_MODE_SILENT || nm?.isNotificationPolicyAccessGranted == true) {
                am.ringerMode = savedRingerMode
            }
            emitLog("Restored normal Android phone ringer")
        } catch (_: Exception) {
        } finally {
            audioSilencedByBridge = false
        }
    }

    private fun emitIncomingRinging(phoneArg: String, detailText: String) {
        if (!callerIdEnabled) return
        val cleanPhone = phoneArg.trim()
        val now = System.currentTimeMillis()
        val alreadyRingingSame =
            lastCallState == TelephonyManager.CALL_STATE_RINGING &&
                (now - lastRingingEmittedAtMs) < 12000 &&
                (cleanPhone.isBlank() || cleanPhone == activeCallPhone)

        if (cleanPhone.isNotBlank()) activeCallPhone = cleanPhone
        lastCallState = TelephonyManager.CALL_STATE_RINGING
        if (alreadyRingingSame) return

        lastRingingEmittedAtMs = now
        val envelope = JSONObject()
            .put("event", "call:event")
            .put(
                "data",
                JSONObject()
                    .put("status", "ringing_incoming")
                    .put("direction", "incoming")
                    .put("phone", activeCallPhone.ifBlank { "Unknown Caller" })
                    .put("detail", detailText)
                    .put("timestamp", isoNow(now))
            )
        emitLog("Incoming call routed to POS: ${activeCallPhone.ifBlank { "Unknown" }}")
        dispatchOutgoingEvent(envelope)
    }

    private fun handlePhoneStateTransition(stateStr: String, phoneArg: String) {
        if (phoneArg.isNotBlank()) activeCallPhone = phoneArg
        val nextState = when (stateStr) {
            TelephonyManager.EXTRA_STATE_RINGING -> TelephonyManager.CALL_STATE_RINGING
            TelephonyManager.EXTRA_STATE_OFFHOOK -> TelephonyManager.CALL_STATE_OFFHOOK
            else -> TelephonyManager.CALL_STATE_IDLE
        }

        if (nextState == TelephonyManager.CALL_STATE_RINGING) {
            emitIncomingRinging(
                phoneArg,
                if (shouldSuppressAndroidAlerts()) "Incoming SIM Call (Phone Silenced)" else "Incoming SIM Call on Android"
            )
        } else if (nextState == TelephonyManager.CALL_STATE_OFFHOOK) {
            val dir = if (lastCallState == TelephonyManager.CALL_STATE_RINGING) "incoming" else "outgoing"
            lastCallState = TelephonyManager.CALL_STATE_OFFHOOK
            val envelope = JSONObject()
                .put("event", "call:event")
                .put(
                    "data",
                    JSONObject()
                        .put("status", "active")
                        .put("direction", dir)
                        .put("phone", activeCallPhone.ifBlank { "Connected Call" })
                        .put("detail", "Voice call active on Android")
                        .put("timestamp", isoNow())
                )
            emitLog("Call active ($dir)")
            dispatchOutgoingEvent(envelope)
        } else if (nextState == TelephonyManager.CALL_STATE_IDLE && lastCallState != TelephonyManager.CALL_STATE_IDLE) {
            val dir = if (lastCallState == TelephonyManager.CALL_STATE_RINGING) "incoming" else "outgoing"
            lastCallState = TelephonyManager.CALL_STATE_IDLE
            val envelope = JSONObject()
                .put("event", "call:event")
                .put(
                    "data",
                    JSONObject()
                        .put("status", "ended")
                        .put("direction", dir)
                        .put("phone", activeCallPhone.ifBlank { "Unknown" })
                        .put("detail", "Call ended on Android")
                        .put("timestamp", isoNow())
                )
            activeCallPhone = ""
            emitLog("Call ended")
            dispatchOutgoingEvent(envelope)
        }
    }

    private fun connectRelayWebSocket() {
        if (serverUrl.isBlank() || deviceToken.isBlank()) {
            relayWsOpen = false
            relayPosClientOnline = false
            refreshPosConnectionAndSilencing()
            return
        }
        try {
            ws?.close(1000, "Reconnect")
        } catch (_: Exception) {
        }

        currentConnectionState = CONN_CONNECTING
        latestStatusText = "Connecting to POS Server..."
        broadcastState()

        val wsUrl = serverUrl.trimEnd('/')
            .replaceFirst("https://", "wss://")
            .replaceFirst("http://", "ws://") + "/ws/android-bridge?role=device"

        val req = Request.Builder()
            .url(wsUrl)
            .addHeader("Authorization", "Bearer $deviceToken")
            .build()

        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                relayWsOpen = true
                emitLog("Connected to POS WebSocket Relay")
                pushTelemetrySnapshot()
                refreshPosConnectionAndSilencing()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                worker.execute {
                    try {
                        val json = JSONObject(text)
                        val eventName = json.optString("event")
                        if (eventName == "pos:presence") {
                            val data = json.optJSONObject("data")
                            relayPosClientOnline = data?.optBoolean("posConnected", false) == true
                            refreshPosConnectionAndSilencing()
                            return@execute
                        }
                        if (eventName == "cmd") {
                            relayPosClientOnline = true
                            refreshPosConnectionAndSilencing()
                            val type = json.optString("type")
                            val cmdId = json.optString("commandId")
                            val payload = json.optJSONObject("payload") ?: JSONObject()
                            val res = executeCommandSync(type, cmdId, payload)
                            webSocket.send(
                                JSONObject()
                                    .put("event", "cmd:result")
                                    .put("commandId", cmdId)
                                    .put("ok", res.optBoolean("ok", false))
                                    .put("data", res)
                                    .toString()
                            )
                        }
                    } catch (_: Exception) {
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                relayWsOpen = false
                relayPosClientOnline = false
                refreshPosConnectionAndSilencing()
                emitLog("Relay connection lost: ${t.message}")
                worker.execute {
                    Thread.sleep(4000)
                    if (isRunning && transport == "wifi") connectRelayWebSocket()
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                relayWsOpen = false
                relayPosClientOnline = false
                refreshPosConnectionAndSilencing()
            }
        })
    }

    private fun pushTelemetrySnapshot() {
        val env = JSONObject()
            .put("event", "telemetry")
            .put("data", buildTelemetryJson())
        try {
            ws?.send(env.toString())
        } catch (_: Exception) {
        }
        localServer?.broadcastJson(env)
        bluetoothServer?.broadcastJson(env)
    }

    private fun dispatchOutgoingEvent(envelope: JSONObject) {
        try {
            ws?.send(envelope.toString())
        } catch (_: Exception) {
        }
        localServer?.broadcastJson(envelope)
        bluetoothServer?.broadcastJson(envelope)
    }

    @SuppressLint("MissingPermission")
    private fun executeCommandSync(type: String, commandId: String, payload: JSONObject): JSONObject {
        return when (type) {
            "ping" -> JSONObject().put("ok", true).put("telemetry", buildTelemetryJson())
            "set_caller_id" -> {
                callerIdEnabled = payload.optBoolean("enabled", true)
                JSONObject().put("ok", true)
            }
            "set_pos_silent_mode" -> {
                val enabled = payload.optBoolean("enabled", true)
                setSilentModePreference(this, enabled)
                refreshPosConnectionAndSilencing()
                JSONObject().put("ok", true).put("telemetry", buildTelemetryJson())
            }
            "send_sms" -> sendSmsWithReport(
                commandId = commandId,
                phone = payload.optString("phone", ""),
                text = payload.optString("text", ""),
                requestDelivery = payload.optBoolean("requestDeliveryReports", true)
            )
            "sync_sms" -> {
                val limit = payload.optInt("limit", 40).coerceIn(1, 100)
                val messages = readPhoneSmsInbox(limit)
                JSONObject().put("ok", true).put("messages", messages)
            }
            "dial_call" -> dialVoiceCall(payload.optString("phone", ""))
            "answer_call" -> answerVoiceCall()
            "hangup_call" -> hangupVoiceCall()
            "send_dtmf" -> {
                val d = payload.optString("digit", "").firstOrNull()
                if (d != null) HspaInCallService.sendDtmf(d)
                JSONObject().put("ok", true)
            }
            else -> JSONObject().put("ok", false).put("error", "Unknown command: $type")
        }
    }

    private fun sendSmsWithReport(
        commandId: String,
        phone: String,
        text: String,
        requestDelivery: Boolean
    ): JSONObject {
        if (phone.isBlank() || text.isBlank()) {
            return JSONObject().put("ok", false).put("error", "Phone and message text are required.")
        }

        val smsManager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            getSystemService(SmsManager::class.java)
        } else {
            @Suppress("DEPRECATION")
            SmsManager.getDefault()
        } ?: return JSONObject().put("ok", false).put("error", "SmsManager unavailable on this device.")

        val parts = smsManager.divideMessage(text)
        val latch = CountDownLatch(1)
        var sentOk = false
        var sentError: String? = null
        val sentAction = "com.chagro.SMS_SENT_$commandId"
        val delivAction = "com.chagro.SMS_DELIVERED_$commandId"
        val msgRef = (System.currentTimeMillis() and 0xFF).toInt()

        val sentReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, i: Intent?) {
                sentOk = resultCode == Activity.RESULT_OK
                if (!sentOk) {
                    sentError = "Android SmsManager error code $resultCode"
                }
                latch.countDown()
            }
        }
        val delivReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, i: Intent?) {
                val delivered = resultCode == Activity.RESULT_OK
                dispatchOutgoingEvent(
                    JSONObject()
                        .put("event", "sms:delivery_report")
                        .put(
                            "data",
                            JSONObject()
                                .put("messageRef", msgRef)
                                .put("recipientDigits", phone.replace(Regex("[^\\d]"), ""))
                                .put("deliveryStage", if (delivered) "Delivered" else "Failed")
                                .put(
                                    "description",
                                    if (delivered) "Delivered to handset (Android SIM report)"
                                    else "SMS delivery failed on carrier"
                                )
                        )
                )
                try {
                    unregisterReceiver(this)
                } catch (_: Exception) {
                }
            }
        }

        val receiverFlags = if (Build.VERSION.SDK_INT >= 33) Context.RECEIVER_NOT_EXPORTED else 0
        registerReceiver(sentReceiver, IntentFilter(sentAction), receiverFlags)
        if (requestDelivery) {
            registerReceiver(delivReceiver, IntentFilter(delivAction), receiverFlags)
        }

        val sentIntents = ArrayList<PendingIntent>(parts.size)
        val delivIntents = ArrayList<PendingIntent>(parts.size)
        for (idx in parts.indices) {
            sentIntents.add(
                PendingIntent.getBroadcast(
                    this,
                    idx,
                    Intent(sentAction).setPackage(packageName),
                    PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            if (requestDelivery) {
                delivIntents.add(
                    PendingIntent.getBroadcast(
                        this,
                        100 + idx,
                        Intent(delivAction).setPackage(packageName),
                        PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE
                    )
                )
            }
        }

        return try {
            smsManager.sendMultipartTextMessage(
                phone,
                null,
                parts,
                sentIntents,
                if (requestDelivery) delivIntents else null
            )
            latch.await(20, TimeUnit.SECONDS)
            try {
                unregisterReceiver(sentReceiver)
            } catch (_: Exception) {
            }
            emitLog(if (sentOk) "Sent SMS to $phone (${parts.size} parts)" else "SMS failed: $sentError")
            JSONObject()
                .put("ok", sentOk)
                .put("messageRef", msgRef)
                .put("segments", parts.size)
                .put("deliveryStage", if (sentOk) "Sent to Network" else "Failed")
                .put("error", sentError)
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: "Failed to send SMS")
        }
    }

    private fun readPhoneSmsInbox(limit: Int): JSONArray {
        val arr = JSONArray()
        try {
            val cursor = contentResolver.query(
                Telephony.Sms.Inbox.CONTENT_URI,
                arrayOf("_id", "address", "body", "date"),
                null,
                null,
                "date DESC"
            )
            cursor?.use { c ->
                var count = 0
                while (c.moveToNext() && count < limit) {
                    val id = c.getString(0) ?: "$count"
                    val phone = c.getString(1) ?: "Unknown"
                    val body = c.getString(2) ?: ""
                    val dateMs = c.getLong(3)
                    arr.put(
                        JSONObject()
                            .put("id", "and-inbox-$id")
                            .put("phone", phone)
                            .put("text", body)
                            .put("timestamp", isoNow(dateMs))
                    )
                    count++
                }
            }
        } catch (e: Exception) {
            emitLog("SMS inbox read error: ${e.message}")
        }
        return arr
    }

    @SuppressLint("MissingPermission")
    private fun dialVoiceCall(phone: String): JSONObject {
        if (phone.isBlank()) {
            return JSONObject().put("ok", false).put("error", "Phone number required.")
        }
        return try {
            activeCallPhone = phone
            val uri = Uri.fromParts("tel", phone, null)
            val telecom = getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
            if (telecom != null) {
                telecom.placeCall(uri, null)
            } else {
                val i = Intent(Intent.ACTION_CALL, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(i)
            }
            emitLog("Dialing $phone...")
            JSONObject().put("ok", true).put("dialedNumber", phone)
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: "Could not start call")
        }
    }

    @SuppressLint("MissingPermission")
    private fun answerVoiceCall(): JSONObject {
        return try {
            if (HspaInCallService.answerActiveRingingCall()) {
                return JSONObject().put("ok", true)
            }
            val telecom = getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
            @Suppress("DEPRECATION")
            telecom?.acceptRingingCall()
            JSONObject().put("ok", true)
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: "Could not answer call")
        }
    }

    @SuppressLint("MissingPermission")
    private fun hangupVoiceCall(): JSONObject {
        return try {
            if (HspaInCallService.hangupActiveCall()) {
                return JSONObject().put("ok", true)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val telecom = getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
                @Suppress("DEPRECATION")
                telecom?.endCall()
            }
            JSONObject().put("ok", true)
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: "Could not hang up call")
        }
    }

    @SuppressLint("MissingPermission")
    private fun buildTelemetryJson(): JSONObject {
        val tm = getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        val bm = getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val batteryPct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val simState = when (tm?.simState) {
            TelephonyManager.SIM_STATE_READY -> "READY"
            TelephonyManager.SIM_STATE_ABSENT -> "ABSENT"
            else -> "UNKNOWN"
        }
        return JSONObject()
            .put("deviceName", "${Build.MANUFACTURER} ${Build.MODEL}")
            .put("model", Build.MODEL)
            .put("manufacturer", Build.MANUFACTURER)
            .put("androidVersion", Build.VERSION.RELEASE)
            .put("operatorName", tm?.networkOperatorName ?: tm?.simOperatorName ?: "Android SIM")
            .put("simStatus", simState)
            .put("batteryPct", if (batteryPct in 0..100) batteryPct else 100)
            .put("localIp", getLocalIpv4Address())
            .put("localPort", 8765)
            .put("transport", transport)
            .put("appVersion", "1.1.0")
            .put("posOnlySilentMode", posOnlySilentMode)
            .put("posActivelyConnected", posActivelyConnected)
            .put("isDefaultSmsApp", isDefaultSmsApp(this))
            .put("isDefaultDialer", isDefaultDialer(this))
            .put("isCallScreeningActive", isCallScreeningHeld(this))
            .put("isNotificationShieldActive", AgroNotificationBlockerService.isConnected)
            .put("isDndAccessGranted", isDndAccessGranted(this))
    }

    private fun isoNow(ms: Long = System.currentTimeMillis()): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date(ms))
    }

    private fun emitLog(msg: String) {
        sendBroadcast(Intent(BROADCAST_LOG).putExtra("line", msg).setPackage(packageName))
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                "agro_hspa_bridge",
                "AgroPOS HSPA Modem Bridge",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, "agro_hspa_bridge")
            .setContentTitle("AgroPOS HSPA Bridge")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }
}
