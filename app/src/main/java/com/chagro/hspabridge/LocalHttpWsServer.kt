package com.chagro.hspabridge

import android.util.Base64
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Lightweight embedded RFC-6455 WebSocket + HTTP server listening on port 8765.
 * Enables Direct Wi-Fi IP, USB Tethering IP, and USB ADB Forward (ws://127.0.0.1:8765)
 * connections straight from the AgroPOS browser without external dependencies.
 */
class LocalHttpWsServer(
    private val port: Int = 8765,
    private val onCommand: (type: String, commandId: String, payload: JSONObject) -> JSONObject,
    private val getStatusSnapshot: () -> JSONObject,
    private val onLog: (String) -> Unit,
    private val onClientCountChanged: ((Int) -> Unit)? = null
) {
    private val executor = Executors.newCachedThreadPool()
    private val wsClients = CopyOnWriteArrayList<WsClient>()
    @Volatile
    private var running = false
    private var serverSocket: ServerSocket? = null

    fun hasConnectedClient(): Boolean = wsClients.isNotEmpty()

    private class WsClient(val socket: Socket, val out: OutputStream) {
        @Synchronized
        fun sendText(text: String) {
            val payload = text.toByteArray(Charsets.UTF_8)
            val header = ByteArrayOutputStream()
            header.write(0x81) // FIN + text frame
            when {
                payload.size <= 125 -> header.write(payload.size)
                payload.size <= 65535 -> {
                    header.write(126)
                    header.write((payload.size shr 8) and 0xFF)
                    header.write(payload.size and 0xFF)
                }
                else -> {
                    header.write(127)
                    val len = payload.size.toLong()
                    for (i in 7 downTo 0) {
                        header.write(((len shr (i * 8)) and 0xFF).toInt())
                    }
                }
            }
            out.write(header.toByteArray())
            out.write(payload)
            out.flush()
        }
    }

    fun start() {
        if (running) return
        running = true
        executor.execute {
            try {
                serverSocket = ServerSocket(port).apply { reuseAddress = true }
                onLog("Local IP / USB Bridge Server listening on port $port")
                while (running) {
                    val client = serverSocket?.accept() ?: break
                    executor.execute { handleClient(client) }
                }
            } catch (e: Exception) {
                if (running) {
                    onLog("Local server error: ${e.message}")
                }
            }
        }
    }

    fun stop() {
        running = false
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        for (c in wsClients) {
            try {
                c.socket.close()
            } catch (_: Exception) {
            }
        }
        wsClients.clear()
        onClientCountChanged?.invoke(0)
    }

    fun broadcastJson(envelope: JSONObject) {
        val text = envelope.toString()
        for (client in wsClients) {
            try {
                client.sendText(text)
            } catch (_: Exception) {
                wsClients.remove(client)
                onClientCountChanged?.invoke(wsClients.size)
                try {
                    client.socket.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun handleClient(socket: Socket) {
        try {
            val input = BufferedInputStream(socket.getInputStream())
            val out = socket.getOutputStream()
            val requestHeaders = readHttpHeaders(input) ?: run {
                socket.close()
                return
            }

            val firstLine = requestHeaders.firstOrNull() ?: ""
            val parts = firstLine.split(" ")
            val method = parts.getOrNull(0)?.uppercase() ?: "GET"
            val rawPath = parts.getOrNull(1) ?: "/"
            val headers = mutableMapOf<String, String>()
            for (line in requestHeaders.drop(1)) {
                val idx = line.indexOf(':')
                if (idx > 0) {
                    headers[line.substring(0, idx).trim().lowercase()] =
                        line.substring(idx + 1).trim()
                }
            }

            if (headers["upgrade"]?.equals("websocket", ignoreCase = true) == true) {
                val wsKey = headers["sec-websocket-key"]
                if (wsKey.isNullOrBlank()) {
                    socket.close()
                    return
                }
                val accept = Base64.encodeToString(
                    MessageDigest.getInstance("SHA-1")
                        .digest((wsKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()),
                    Base64.NO_WRAP
                )
                val handshake = buildString {
                    append("HTTP/1.1 101 Switching Protocols\r\n")
                    append("Upgrade: websocket\r\n")
                    append("Connection: Upgrade\r\n")
                    append("Sec-WebSocket-Accept: ").append(accept).append("\r\n\r\n")
                }
                out.write(handshake.toByteArray(Charsets.UTF_8))
                out.flush()

                val wsClient = WsClient(socket, out)
                wsClients.add(wsClient)
                onClientCountChanged?.invoke(wsClients.size)
                wsClient.sendText(
                    JSONObject()
                        .put("event", "telemetry")
                        .put("data", getStatusSnapshot())
                        .toString()
                )
                readWebSocketLoop(input, wsClient)
                wsClients.remove(wsClient)
                onClientCountChanged?.invoke(wsClients.size)
                socket.close()
                return
            }

            if (method == "OPTIONS") {
                writeHttpJson(out, 200, "{}")
                socket.close()
                return
            }

            val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
            val bodyBytes = if (contentLength > 0) readExact(input, contentLength) else ByteArray(0)
            val bodyText = String(bodyBytes, Charsets.UTF_8)

            when {
                rawPath.startsWith("/status") -> {
                    writeHttpJson(out, 200, getStatusSnapshot().toString())
                }
                rawPath.startsWith("/command") && method == "POST" -> {
                    val json = JSONObject(if (bodyText.isBlank()) "{}" else bodyText)
                    val type = json.optString("type", "")
                    val cmdId = json.optString("commandId", "http-${System.currentTimeMillis()}")
                    val payload = json.optJSONObject("payload") ?: JSONObject()
                    val result = onCommand(type, cmdId, payload)
                    writeHttpJson(out, 200, result.toString())
                }
                else -> {
                    writeHttpJson(
                        out,
                        404,
                        JSONObject().put("ok", false).put("error", "Not found").toString()
                    )
                }
            }
            socket.close()
        } catch (_: Exception) {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun readWebSocketLoop(input: InputStream, client: WsClient) {
        while (running) {
            val b1 = input.read()
            if (b1 == -1) break
            val b2 = input.read()
            if (b2 == -1) break
            val opcode = b1 and 0x0F
            if (opcode == 0x08) break // Close
            val masked = (b2 and 0x80) != 0
            var len = (b2 and 0x7F).toLong()
            if (len == 126L) {
                len = (((input.read() and 0xFF) shl 8) or (input.read() and 0xFF)).toLong()
            } else if (len == 127L) {
                len = 0
                for (i in 0 until 8) {
                    len = (len shl 8) or (input.read() and 0xFF).toLong()
                }
            }
            val mask = if (masked) readExact(input, 4) else ByteArray(0)
            val payload = readExact(input, len.toInt())
            if (masked) {
                for (i in payload.indices) {
                    payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
                }
            }
            if (opcode == 0x09) {
                // Pong
                client.out.write(0x8A)
                client.out.write(0)
                client.out.flush()
                continue
            }
            if (opcode == 0x01) {
                val msg = String(payload, Charsets.UTF_8)
                try {
                    val json = JSONObject(msg)
                    if (json.optString("event") == "cmd") {
                        val type = json.optString("type", "")
                        val cmdId = json.optString("commandId", "")
                        val p = json.optJSONObject("payload") ?: JSONObject()
                        executor.execute {
                            val res = onCommand(type, cmdId, p)
                            client.sendText(
                                JSONObject()
                                    .put("event", "cmd:result")
                                    .put("commandId", cmdId)
                                    .put("ok", res.optBoolean("ok", false))
                                    .put("data", res)
                                    .toString()
                            )
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun readHttpHeaders(input: InputStream): List<String>? {
        val lines = mutableListOf<String>()
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c == -1) return null
            if (c == '\n'.code) {
                val line = sb.toString().trimEnd('\r')
                sb.clear()
                if (line.isEmpty()) break
                lines.add(line)
            } else {
                sb.append(c.toChar())
            }
        }
        return lines
    }

    private fun readExact(input: InputStream, count: Int): ByteArray {
        val buf = ByteArray(count)
        var read = 0
        while (read < count) {
            val n = input.read(buf, read, count - read)
            if (n <= 0) break
            read += n
        }
        return buf
    }

    private fun writeHttpJson(out: OutputStream, status: Int, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 ").append(status).append(" OK\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
            append("Access-Control-Allow-Headers: Content-Type, Authorization\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n\r\n")
        }
        out.write(headers.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }
}
