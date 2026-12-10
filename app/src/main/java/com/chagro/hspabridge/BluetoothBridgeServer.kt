package com.chagro.hspabridge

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
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.os.ParcelUuid
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Dual Bluetooth Bridge:
 * 1. Classic Bluetooth SPP RFCOMM Server (UUID 00001101-...) speaking 3GPP AT Commands OR JSON lines
 *    so Windows/Mac/Linux Bluetooth Serial COM ports connect straight via Web Serial!
 * 2. BLE GATT Nordic UART Peripheral (Service 6E400001-...) so Chrome/Edge Web Bluetooth connects wirelessly!
 */
@SuppressLint("MissingPermission")
class BluetoothBridgeServer(
    private val context: Context,
    private val onCommand: (type: String, commandId: String, payload: JSONObject) -> JSONObject,
    private val getStatusSnapshot: () -> JSONObject,
    private val onLog: (String) -> Unit,
    private val onClientCountChanged: ((Int) -> Unit)? = null
) {
    companion object {
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        val BLE_UART_SERVICE: UUID = UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E")
        val BLE_UART_RX_CHAR: UUID = UUID.fromString("6E400002-B5A3-F393-E0A9-E50E24DCCA9E")
        val BLE_UART_TX_CHAR: UUID = UUID.fromString("6E400003-B5A3-F393-E0A9-E50E24DCCA9E")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34f9")
    }

    private val executor = Executors.newCachedThreadPool()
    private val sppClients = CopyOnWriteArrayList<SppClient>()
    private val bleDevices = CopyOnWriteArrayList<BluetoothDevice>()
    private val bleRxBuffer = StringBuilder()

    @Volatile
    private var running = false
    private var sppServerSocket: BluetoothServerSocket? = null
    private var gattServer: BluetoothGattServer? = null
    private var txChar: BluetoothGattCharacteristic? = null
    private var advertiser: BluetoothLeAdvertiser? = null

    fun hasConnectedClient(): Boolean = sppClients.isNotEmpty() || bleDevices.isNotEmpty()

    private fun notifyClientCount() {
        onClientCountChanged?.invoke(sppClients.size + bleDevices.size)
    }

    private class SppClient(val socket: BluetoothSocket, val out: OutputStream) {
        @Synchronized
        fun writeText(text: String) {
            out.write(text.toByteArray(Charsets.UTF_8))
            out.flush()
        }
    }

    fun start() {
        if (running) return
        running = true
        val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = bm?.adapter ?: return
        if (!adapter.isEnabled) {
            onLog("Bluetooth is disabled on phone; enable Bluetooth for SPP/BLE mode.")
            return
        }

        startSppServer(adapter)
        startBleGattServer(bm, adapter)
    }

    fun stop() {
        running = false
        try {
            sppServerSocket?.close()
        } catch (_: Exception) {
        }
        for (c in sppClients) {
            try {
                c.socket.close()
            } catch (_: Exception) {
            }
        }
        sppClients.clear()
        try {
            advertiser?.stopAdvertising(advertiseCallback)
            gattServer?.close()
        } catch (_: Exception) {
        }
        bleDevices.clear()
        notifyClientCount()
    }

    fun broadcastJson(envelope: JSONObject) {
        val line = envelope.toString() + "\n"
        // Send to BLE GATT subscribers in 20-byte safe chunks
        sendBleNotification(line)

        // Send AT-equivalent unsolicited notice to Classic SPP COM clients
        val event = envelope.optString("event")
        val data = envelope.optJSONObject("data") ?: JSONObject()
        val atNotice = when (event) {
            "sms:incoming" -> {
                val phone = data.optString("phone", "")
                val text = data.optString("text", "")
                "+CMT: \"$phone\",,\"\"\r\n$text\r\n"
            }
            "call:event" -> {
                when (data.optString("status")) {
                    "ringing_incoming" -> "RING\r\n+CLIP: \"${data.optString("phone")}\",145\r\n"
                    "busy" -> "BUSY\r\n"
                    "no_answer" -> "NO ANSWER\r\n"
                    "ended" -> "NO CARRIER\r\n"
                    else -> ""
                }
            }
            else -> ""
        }
        if (atNotice.isNotEmpty()) {
            for (c in sppClients) {
                try {
                    c.writeText(atNotice)
                } catch (_: Exception) {
                    sppClients.remove(c)
                }
            }
        }
    }

    private fun startSppServer(adapter: BluetoothAdapter) {
        executor.execute {
            try {
                sppServerSocket = adapter.listenUsingRfcommWithServiceRecord(
                    "AgroPOS-HSPA-Bridge",
                    SPP_UUID
                )
                onLog("Bluetooth SPP AT Serial ready (AgroPOS-HSPA-Bridge)")
                while (running) {
                    val sock = sppServerSocket?.accept() ?: break
                    executor.execute { handleSppClient(sock) }
                }
            } catch (e: Exception) {
                if (running) {
                    onLog("Bluetooth SPP notice: ${e.message}")
                }
            }
        }
    }

    private fun handleSppClient(socket: BluetoothSocket) {
        val client = SppClient(socket, socket.outputStream)
        sppClients.add(client)
        notifyClientCount()
        onLog("Bluetooth SPP client connected: ${socket.remoteDevice?.name ?: "PC"}")
        try {
            val reader = BufferedReader(InputStreamReader(socket.inputStream, Charsets.UTF_8))
            var awaitingCmgsPhone: String? = null
            val cmgsBody = StringBuilder()

            while (running) {
                if (awaitingCmgsPhone != null) {
                    val ch = reader.read()
                    if (ch == -1) break
                    if (ch == 0x1A) {
                        val res = onCommand(
                            "send_sms",
                            "bt-spp-${System.currentTimeMillis()}",
                            JSONObject().put("phone", awaitingCmgsPhone).put("text", cmgsBody.toString())
                        )
                        awaitingCmgsPhone = null
                        cmgsBody.clear()
                        if (res.optBoolean("ok", false)) {
                            client.writeText("\r\n+CMGS: ${res.optInt("messageRef", 1)}\r\n\r\nOK\r\n")
                        } else {
                            client.writeText("\r\n+CMS ERROR: 500\r\n")
                        }
                    } else if (ch == 0x1B) {
                        awaitingCmgsPhone = null
                        cmgsBody.clear()
                        client.writeText("\r\nOK\r\n")
                    } else {
                        cmgsBody.append(ch.toChar())
                    }
                    continue
                }

                val rawLine = reader.readLine() ?: break
                val cmd = rawLine.trim()
                if (cmd.isEmpty()) continue

                if (cmd.startsWith("{")) {
                    // Direct JSON command over Bluetooth SPP
                    val json = JSONObject(cmd)
                    val res = onCommand(
                        json.optString("type"),
                        json.optString("commandId", "bt-${System.currentTimeMillis()}"),
                        json.optJSONObject("payload") ?: JSONObject()
                    )
                    client.writeText(res.toString() + "\n")
                    continue
                }

                val upper = cmd.uppercase()
                when {
                    upper == "AT" || upper.startsWith("ATE") || upper.startsWith("AT+CMEE") ||
                        upper.startsWith("AT+CNMI") || upper.startsWith("AT+CLIP") ||
                        upper.startsWith("AT+CRC") || upper.startsWith("AT+CMUT") -> {
                        client.writeText("OK\r\n")
                    }
                    upper == "AT+CGMI" -> {
                        client.writeText("${android.os.Build.MANUFACTURER}\r\nOK\r\n")
                    }
                    upper == "AT+CGMM" -> {
                        client.writeText("${android.os.Build.MODEL} (Android BT Bridge)\r\nOK\r\n")
                    }
                    upper == "AT+CPIN?" -> {
                        client.writeText("+CPIN: READY\r\nOK\r\n")
                    }
                    upper == "AT+CREG?" -> {
                        client.writeText("+CREG: 0,1\r\nOK\r\n")
                    }
                    upper == "AT+CSQ" -> {
                        client.writeText("+CSQ: 22,99\r\nOK\r\n")
                    }
                    upper == "AT+CSCA?" -> {
                        client.writeText("+CSCA: \"+923000000000\",145\r\nOK\r\n")
                    }
                    upper == "AT+CMGF=?" -> {
                        client.writeText("+CMGF: (1)\r\nOK\r\n")
                    }
                    upper.startsWith("AT+CMGF=") -> {
                        client.writeText(if (upper.endsWith("=1")) "OK\r\n" else "ERROR\r\n")
                    }
                    upper == "AT+CSCS=?" -> {
                        client.writeText("+CSCS: (\"GSM\",\"UTF-8\",\"UCS2\")\r\nOK\r\n")
                    }
                    upper.startsWith("AT+CSCS=") -> {
                        client.writeText("OK\r\n")
                    }
                    upper.startsWith("AT+CMGS=\"") -> {
                        val phone = cmd.substringAfter("\"").substringBefore("\"")
                        awaitingCmgsPhone = phone
                        client.writeText("> ")
                    }
                    upper.startsWith("ATD") && upper.endsWith(";") -> {
                        val phone = cmd.substring(3, cmd.length - 1)
                        val res = onCommand(
                            "dial_call",
                            "bt-dial-${System.currentTimeMillis()}",
                            JSONObject().put("phone", phone)
                        )
                        client.writeText(if (res.optBoolean("ok")) "OK\r\n" else "ERROR\r\n")
                    }
                    upper == "ATA" -> {
                        val res = onCommand("answer_call", "bt-ans-${System.currentTimeMillis()}", JSONObject())
                        client.writeText(if (res.optBoolean("ok")) "OK\r\n" else "ERROR\r\n")
                    }
                    upper == "ATH" || upper == "AT+CHUP" -> {
                        onCommand("hangup_call", "bt-hup-${System.currentTimeMillis()}", JSONObject())
                        client.writeText("OK\r\n")
                    }
                    else -> client.writeText("OK\r\n")
                }
            }
        } catch (_: Exception) {
        } finally {
            sppClients.remove(client)
            notifyClientCount()
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun startBleGattServer(bm: BluetoothManager, adapter: BluetoothAdapter) {
        try {
            gattServer = bm.openGattServer(context, gattCallback)
            val service = BluetoothGattService(
                BLE_UART_SERVICE,
                BluetoothGattService.SERVICE_TYPE_PRIMARY
            )
            val rx = BluetoothGattCharacteristic(
                BLE_UART_RX_CHAR,
                BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE
            )
            val tx = BluetoothGattCharacteristic(
                BLE_UART_TX_CHAR,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ
            ).apply {
                addDescriptor(
                    BluetoothGattDescriptor(
                        CCCD_UUID,
                        BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
                    )
                )
            }
            txChar = tx
            service.addCharacteristic(rx)
            service.addCharacteristic(tx)
            gattServer?.addService(service)

            advertiser = adapter.bluetoothLeAdvertiser
            val settings = AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setConnectable(true)
                .setTimeout(0)
                .build()
            val data = AdvertiseData.Builder()
                .setIncludeDeviceName(true)
                .addServiceUuid(ParcelUuid(BLE_UART_SERVICE))
                .build()
            advertiser?.startAdvertising(settings, data, advertiseCallback)
            onLog("Bluetooth BLE GATT UART advertising started")
        } catch (e: Exception) {
            onLog("BLE GATT start skipped: ${e.message}")
        }
    }

    private val advertiseCallback = object : AdvertiseCallback() {}

    private val gattCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                if (!bleDevices.contains(device)) bleDevices.add(device)
                notifyClientCount()
                sendBleNotification(
                    JSONObject().put("event", "telemetry").put("data", getStatusSnapshot()).toString() + "\n"
                )
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                bleDevices.remove(device)
                notifyClientCount()
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, value)
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, value)
            }
            if (characteristic.uuid == BLE_UART_RX_CHAR) {
                val chunk = String(value, Charsets.UTF_8)
                synchronized(bleRxBuffer) {
                    bleRxBuffer.append(chunk)
                    while (true) {
                        val nl = bleRxBuffer.indexOf("\n")
                        if (nl < 0) break
                        val line = bleRxBuffer.substring(0, nl).trim()
                        bleRxBuffer.delete(0, nl + 1)
                        if (line.isNotEmpty()) {
                            handleBleJsonLine(line)
                        }
                    }
                }
            }
        }
    }

    private fun handleBleJsonLine(line: String) {
        executor.execute {
            try {
                val json = JSONObject(line)
                val type = json.optString("type")
                val cmdId = json.optString("commandId", "")
                val payload = json.optJSONObject("payload") ?: JSONObject()
                val res = onCommand(type, cmdId, payload)
                sendBleNotification(
                    JSONObject()
                        .put("event", "cmd:result")
                        .put("commandId", cmdId)
                        .put("ok", res.optBoolean("ok", false))
                        .put("data", res)
                        .toString() + "\n"
                )
            } catch (_: Exception) {
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun sendBleNotification(text: String) {
        val srv = gattServer ?: return
        val ch = txChar ?: return
        if (bleDevices.isEmpty()) return
        val bytes = text.toByteArray(Charsets.UTF_8)
        val chunkSize = 20
        for (dev in bleDevices) {
            var offset = 0
            while (offset < bytes.size) {
                val end = minOf(offset + chunkSize, bytes.size)
                ch.value = bytes.copyOfRange(offset, end)
                srv.notifyCharacteristicChanged(dev, ch, false)
                offset = end
                Thread.sleep(8)
            }
        }
    }
}
