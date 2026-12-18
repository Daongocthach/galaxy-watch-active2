package com.osm.galaxywatch2

import android.content.Context
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Embedded HTTP server on port 8765 for Samsung Galaxy Watch Active 2 (Tizen Web App).
 * Serves:
 * - GET /state : JSON navigation state + frame sequence number
 * - GET /frame : Latest 360x360 JPEG map snapshot
 * - GET /wgt   : Packaged Tizen .wgt file from assets
 * - POST /cmd  : Watch commands (e.g. zoom_in / zoom_out from touch bezel)
 */
class WatchHttpServer(
    private val context: Context,
    private val port: Int = DEFAULT_PORT,
    private val onWatchCommand: (String) -> Unit
) {
    companion object {
        const val DEFAULT_PORT = 8765

        fun getLocalIpAddress(): String? {
            return try {
                val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
                for (iface in ifaces) {
                    if (!iface.isUp || iface.isLoopback) continue
                    for (addr in iface.inetAddresses) {
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            return addr.hostAddress
                        }
                    }
                }
                null
            } catch (_: Exception) {
                null
            }
        }
    }

    data class NavState(
        val turnText: String = "",
        val streetText: String = "",
        val totalDistText: String = "",
        val totalDurText: String = ""
    )

    private val seq = AtomicInteger(0)
    @Volatile
    private var latestFrameJpeg: ByteArray? = null
    @Volatile
    private var latestState: NavState = NavState()
    @Volatile
    var lastWatchSeenMs: Long = 0L
        private set

    private var serverSocket: ServerSocket? = null
    private var running = false
    private val executor = Executors.newCachedThreadPool()

    fun start() {
        if (running) return
        running = true
        executor.execute {
            try {
                val ss = ServerSocket(port)
                serverSocket = ss
                while (running) {
                    val client = ss.accept()
                    executor.execute { handleClient(client) }
                }
            } catch (_: Exception) {
                // Server stopped
            }
        }
    }

    fun stop() {
        running = false
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
    }

    fun updateFrame(jpegBytes: ByteArray, state: NavState) {
        latestFrameJpeg = jpegBytes
        latestState = state
        seq.incrementAndGet()
    }

    fun updateNavOnly(state: NavState) {
        latestState = state
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 4000
            val input = BufferedInputStream(s.getInputStream())
            val out = s.getOutputStream()

            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val path = parts[1].substringBefore("?")

            var contentLength = 0
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Content-Length:", ignoreCase = true)) {
                    contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
                }
            }

            if (method == "OPTIONS") {
                sendResponse(out, 204, "text/plain", ByteArray(0))
                return
            }

            when {
                method == "GET" && path == "/state" -> {
                    lastWatchSeenMs = System.currentTimeMillis()
                    val st = latestState
                    val json = JSONObject()
                        .put("seq", seq.get())
                        .put("hasFrame", latestFrameJpeg != null)
                        .put("turnText", st.turnText)
                        .put("streetText", st.streetText)
                        .put("totalDistText", st.totalDistText)
                        .put("totalDurText", st.totalDurText)
                        .toString()
                    sendResponse(out, 200, "application/json; charset=utf-8", json.toByteArray(StandardCharsets.UTF_8))
                }

                method == "GET" && path == "/frame" -> {
                    lastWatchSeenMs = System.currentTimeMillis()
                    val bytes = latestFrameJpeg
                    if (bytes == null) {
                        sendResponse(out, 404, "text/plain", "No frame".toByteArray())
                    } else {
                        sendResponse(out, 200, "image/jpeg", bytes)
                    }
                }

                method == "GET" && path == "/wgt" -> {
                    val bytes = context.assets.open("osm_map_tizen.wgt").use { it.readBytes() }
                    sendResponse(
                        out,
                        200,
                        "application/octet-stream",
                        bytes,
                        extraHeaders = "Content-Disposition: attachment; filename=\"osm_map_tizen.wgt\"\r\n"
                    )
                }

                method == "POST" && path == "/cmd" -> {
                    lastWatchSeenMs = System.currentTimeMillis()
                    val bodyBytes = if (contentLength > 0 && contentLength < 8192) {
                        val buf = ByteArray(contentLength)
                        var read = 0
                        while (read < contentLength) {
                            val n = input.read(buf, read, contentLength - read)
                            if (n <= 0) break
                            read += n
                        }
                        buf
                    } else {
                        ByteArray(0)
                    }
                    val bodyStr = String(bodyBytes, StandardCharsets.UTF_8)
                    val cmd = runCatching { JSONObject(bodyStr).optString("cmd", "") }.getOrDefault("")
                    if (cmd.isNotBlank()) onWatchCommand(cmd)
                    sendResponse(out, 200, "application/json", """{"ok":true}""".toByteArray())
                }

                else -> {
                    sendResponse(out, 404, "text/plain", "Not Found".toByteArray())
                }
            }
        }
    }

    private fun readLine(input: BufferedInputStream): String? {
        val baos = ByteArrayOutputStream()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) return if (baos.size() == 0) null else baos.toString("UTF-8")
            if (b == '\n'.code) {
                val bytes = baos.toByteArray()
                val len = if (prev == '\r'.code && bytes.isNotEmpty()) bytes.size - 1 else bytes.size
                return String(bytes, 0, len, StandardCharsets.UTF_8)
            }
            baos.write(b)
            prev = b
        }
    }

    private fun sendResponse(
        out: OutputStream,
        statusCode: Int,
        contentType: String,
        body: ByteArray,
        extraHeaders: String = ""
    ) {
        val statusText = when (statusCode) {
            200 -> "OK"
            204 -> "No Content"
            404 -> "Not Found"
            else -> "Error"
        }
        val header = buildString {
            append("HTTP/1.1 $statusCode $statusText\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
            append("Access-Control-Allow-Headers: Content-Type\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n")
            append(extraHeaders)
            append("\r\n")
        }
        out.write(header.toByteArray(StandardCharsets.US_ASCII))
        if (body.isNotEmpty()) out.write(body)
        out.flush()
    }
}
