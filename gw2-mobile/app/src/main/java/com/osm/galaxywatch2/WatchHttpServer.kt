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
 * Embedded HTTP server on port 8765 for Samsung Galaxy Watch Active 2.
 * Serves:
 * - GET / (and /index.html, /css/style.css, /js/app.js, /icon.png) : Hosted watch web app for Samsung Internet browser
 * - GET /state : JSON navigation state + frame sequence number.
 *   `/state?since=N` là long-poll: giữ kết nối tới khi có khung mới (seq != N) hoặc hết [LONG_POLL_MS],
 *   nên đồng hồ nhận khung ngay lập tức mà không phải poll liên tục (đỡ pin + Wi-Fi cho cả hai máy).
 * - GET /frame : Latest 360x360 JPEG map snapshot
 * - GET /wgt   : Packaged Tizen .wgt file from assets
 * - POST /cmd  : Watch commands (e.g. zoom_in / zoom_out)
 */
class WatchHttpServer(
    private val context: Context,
    private val port: Int = DEFAULT_PORT,
    private val onWatchCommand: (String) -> Unit
) {
    companion object {
        const val DEFAULT_PORT = 8765
        internal const val LONG_POLL_MS = 8_000L
        private const val WATCH_IDLE_MS = 15_000L

        /** Phân tích `bytes=a-b` / `bytes=a-` / `bytes=-n`; null nếu không có Range hợp lệ. */
        internal fun parseRange(header: String?, size: Int): Pair<Int, Int>? {
            if (header == null || !header.startsWith("bytes=")) return null
            val spec = header.removePrefix("bytes=").substringBefore(",").trim()
            val a = spec.substringBefore("-").trim()
            val b = spec.substringAfter("-", "").trim()
            return when {
                a.isEmpty() -> {
                    val n = b.toIntOrNull() ?: return null
                    maxOf(0, size - n) to size - 1
                }
                else -> {
                    val start = a.toIntOrNull() ?: return null
                    val end = b.toIntOrNull()?.coerceAtMost(size - 1) ?: (size - 1)
                    start to end
                }
            }
        }

        /** Lấy tham số `since` từ query string; null nếu không có/không hợp lệ. */
        internal fun parseSince(query: String): Int? =
            query.split("&").firstOrNull { it.startsWith("since=") }
                ?.substringAfter("=")?.toIntOrNull()

        internal fun pickBestLocalIp(candidates: List<Pair<String, String>>): String? {
            if (candidates.isEmpty()) return null
            val scored = candidates.sortedBy { (ifaceName, ip) ->
                val name = ifaceName.lowercase()
                when {
                    name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("softap") -> 0
                    name.startsWith("wlan") && ip.startsWith("192.168.") -> 1
                    name.startsWith("wlan") -> 2
                    ip.startsWith("192.168.") -> 3
                    name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("pdp") -> 9
                    else -> 5
                }
            }
            return scored.first().second
        }

        fun getLocalIpAddress(): String? {
            return try {
                val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
                val candidates = mutableListOf<Pair<String, String>>()
                for (iface in ifaces) {
                    if (!iface.isUp || iface.isLoopback) continue
                    for (addr in iface.inetAddresses) {
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            addr.hostAddress?.let { ip ->
                                candidates.add(iface.name to ip)
                            }
                        }
                    }
                }
                pickBestLocalIp(candidates)
            } catch (_: Exception) {
                null
            }
        }
    }

    data class NavState(
        val turnText: String = "",
        val streetText: String = "",
        val totalDistText: String = "",
        val totalDurText: String = "",
        val speedKmh: Int = 0,
        val speedLimitKmh: Int = 0,
        val isOverspeed: Boolean = false,
        val isTurnUrgent: Boolean = false
    )

    /** Vị trí người dùng tính theo pixel toàn cục ở [zoom] (đồng hồ tự nội suy cho mượt). */
    data class Pose(val zoom: Int, val x: Double, val y: Double, val bearing: Float, val speed: Float)

    private class CanvasFrame(
        val seq: Int, val jpeg: ByteArray, val zoom: Int, val ox: Int, val oy: Int, val size: Int
    )

    @Volatile
    private var pose: Pose? = null
    /** Giữ 2 ảnh nền gần nhất để request ảnh cũ (đang tải dở) vẫn khớp đúng toạ độ. */
    private val canvases = ArrayDeque<CanvasFrame>()

    private val seq = AtomicInteger(0)
    @Volatile
    private var frameSeq = 0
    private val frameLock = Object()
    @Volatile
    private var latestFrameJpeg: ByteArray? = null
    @Volatile
    private var latestState: NavState = NavState()
    @Volatile
    var lastWatchSeenMs: Long = 0L
        private set

    /** Gọi (trên thread của server) khi đồng hồ kết nối lại sau > [WATCH_IDLE_MS] im lặng. */
    @Volatile
    var onWatchConnected: (() -> Unit)? = null

    /** Cache file tĩnh của web app trong RAM: không đọc lại assets mỗi lần trình duyệt tải trang. */
    private val assetCache = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()

    private var serverSocket: ServerSocket? = null
    private var running = false
    private val executor = Executors.newCachedThreadPool()

    fun start() {
        if (running) return
        running = true
        executor.execute {
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(java.net.InetSocketAddress(port))
                serverSocket = ss
                while (running) {
                    val client = ss.accept()
                    executor.execute {
                        runCatching { handleClient(client) }
                    }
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
        synchronized(frameLock) { frameLock.notifyAll() }
    }

    fun updateFrame(jpegBytes: ByteArray, state: NavState) {
        synchronized(frameLock) {
            latestFrameJpeg = jpegBytes
            latestState = state
            frameSeq = seq.incrementAndGet()
            frameLock.notifyAll()
        }
    }

    fun updatePose(p: Pose) {
        synchronized(frameLock) {
            if (p == pose) return
            pose = p
            seq.incrementAndGet()
            frameLock.notifyAll()
        }
    }

    fun updateCanvas(jpeg: ByteArray, zoom: Int, ox: Int, oy: Int, size: Int) {
        synchronized(frameLock) {
            val s = seq.incrementAndGet()
            canvases.addLast(CanvasFrame(s, jpeg, zoom, ox, oy, size))
            while (canvases.size > 2) canvases.removeFirst()
            frameLock.notifyAll()
        }
    }

    fun updateNavOnly(state: NavState) {
        synchronized(frameLock) {
            if (state == latestState) return
            latestState = state
            // Tăng seq để long-poll trả về chỉ dẫn mới; client chỉ tải lại ảnh khi frameSeq đổi.
            seq.incrementAndGet()
            frameLock.notifyAll()
        }
    }

    private fun markWatchSeen() {
        val now = System.currentTimeMillis()
        val wasIdle = lastWatchSeenMs == 0L || now - lastWatchSeenMs > WATCH_IDLE_MS
        lastWatchSeenMs = now
        if (wasIdle) runCatching { onWatchConnected?.invoke() }
    }

    /** Chờ tới khi seq khác [since] hoặc hết thời gian. */
    private fun awaitChange(since: Int) {
        val deadline = System.currentTimeMillis() + LONG_POLL_MS
        synchronized(frameLock) {
            while (running && seq.get() == since) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) break
                frameLock.wait(left)
            }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 4000
            s.tcpNoDelay = true
            val input = BufferedInputStream(s.getInputStream())
            val out = s.getOutputStream()

            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val path = parts[1].substringBefore("?")
            val query = parts[1].substringAfter("?", "")

            var contentLength = 0
            var rangeHeader: String? = null
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Content-Length:", ignoreCase = true)) {
                    contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
                } else if (line.startsWith("Range:", ignoreCase = true)) {
                    rangeHeader = line.substringAfter(":").trim()
                }
            }

            if (method == "OPTIONS") {
                sendResponse(out, 204, "text/plain", ByteArray(0))
                return
            }

            when {
                method == "GET" && (path == "/" || path == "/index.html") -> {
                    markWatchSeen()
                    serveAsset(out, "webapp/index.html", "text/html; charset=utf-8", cacheable = false)
                }

                method == "GET" && path == "/css/style.css" -> {
                    serveAsset(out, "webapp/css/style.css", "text/css; charset=utf-8", cacheable = false)
                }

                method == "GET" && path == "/js/app.js" -> {
                    serveAsset(out, "webapp/js/app.js", "application/javascript; charset=utf-8", cacheable = false)
                }

                method == "GET" && path == "/media/keepawake.mp4" -> {
                    serveMedia(out, "webapp/media/keepawake.mp4", "video/mp4", rangeHeader)
                }

                method == "GET" && (path == "/icon.png" || path == "/favicon.ico") -> {
                    serveAsset(out, "webapp/icon.png", "image/png")
                }

                method == "GET" && path == "/state" -> {
                    markWatchSeen()
                    parseSince(query)?.let { awaitChange(it) }
                    markWatchSeen()
                    val st: NavState
                    val curSeq: Int
                    val hasFrame: Boolean
                    val curFrameSeq: Int
                    val curPose: Pose?
                    val curCanvas: CanvasFrame?
                    synchronized(frameLock) {
                        curFrameSeq = frameSeq
                        curPose = pose
                        curCanvas = canvases.lastOrNull()
                        st = latestState
                        curSeq = seq.get()
                        hasFrame = latestFrameJpeg != null
                    }
                    val json = JSONObject()
                        .put("seq", curSeq)
                        .put("hasFrame", hasFrame)
                        .put("frameSeq", curFrameSeq)
                    curPose?.let { p ->
                        json.put("pose", JSONObject()
                            .put("z", p.zoom)
                            .put("x", p.x)
                            .put("y", p.y)
                            .put("b", p.bearing.toDouble())
                            .put("v", p.speed.toDouble()))
                    }
                    curCanvas?.let { c ->
                        json.put("canvas", JSONObject()
                            .put("seq", c.seq)
                            .put("z", c.zoom)
                            .put("ox", c.ox)
                            .put("oy", c.oy)
                            .put("size", c.size))
                    }
                    val body = json
                        .put("turnText", st.turnText)
                        .put("streetText", st.streetText)
                        .put("totalDistText", st.totalDistText)
                        .put("totalDurText", st.totalDurText)
                        .put("speedKmh", st.speedKmh)
                        .put("speedLimitKmh", st.speedLimitKmh)
                        .put("isOverspeed", st.isOverspeed)
                        .put("isTurnUrgent", st.isTurnUrgent)
                        .toString()
                    sendResponse(out, 200, "application/json; charset=utf-8", body.toByteArray(StandardCharsets.UTF_8))
                }

                method == "GET" && path == "/canvas" -> {
                    markWatchSeen()
                    val want = query.split("&").firstOrNull { it.startsWith("seq=") }
                        ?.substringAfter("=")?.toIntOrNull()
                    val c = synchronized(frameLock) {
                        canvases.lastOrNull { want == null || it.seq == want }
                    }
                    if (c == null) {
                        sendResponse(out, 404, "text/plain", "No canvas".toByteArray())
                    } else {
                        // URL có seq => nội dung bất biến, cho trình duyệt cache.
                        sendResponse(out, 200, "image/jpeg", c.jpeg,
                            extraHeaders = "Cache-Control: public, max-age=600\r\n")
                    }
                }

                method == "GET" && path == "/frame" -> {
                    markWatchSeen()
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
                    markWatchSeen()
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
            206 -> "Partial Content"
            416 -> "Range Not Satisfiable"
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
            if (!extraHeaders.contains("Cache-Control")) append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n")
            append(extraHeaders)
            append("\r\n")
        }
        out.write(header.toByteArray(StandardCharsets.US_ASCII))
        if (body.isNotEmpty()) out.write(body)
        out.flush()
    }

    /** Video giữ sáng màn hình: hỗ trợ Range (trình duyệt gửi `Range: bytes=0-` khi phát video). */
    private fun serveMedia(out: OutputStream, assetPath: String, contentType: String, range: String?) {
        val bytes = assetCache[assetPath] ?: runCatching {
            context.assets.open(assetPath).use { it.readBytes() }
        }.getOrNull()?.also { assetCache[assetPath] = it }
        if (bytes == null) {
            sendResponse(out, 404, "text/plain", "Asset not found".toByteArray())
            return
        }
        val cache = "Cache-Control: public, max-age=86400\r\nAccept-Ranges: bytes\r\n"
        val r = parseRange(range, bytes.size)
        if (r == null) {
            sendResponse(out, 200, contentType, bytes, extraHeaders = cache)
            return
        }
        val (start, end) = r
        if (start >= bytes.size || start > end) {
            sendResponse(out, 416, "text/plain", ByteArray(0),
                extraHeaders = "Content-Range: bytes */${bytes.size}\r\n")
            return
        }
        sendResponse(out, 206, contentType, bytes.copyOfRange(start, end + 1),
            extraHeaders = cache + "Content-Range: bytes $start-$end/${bytes.size}\r\n")
    }

    private fun serveAsset(
        out: OutputStream,
        assetPath: String,
        contentType: String,
        cacheable: Boolean = true
    ) {
        val bytes = assetCache[assetPath] ?: runCatching {
            context.assets.open(assetPath).use { it.readBytes() }
        }.getOrNull()?.also { assetCache[assetPath] = it }
        if (bytes == null) {
            sendResponse(out, 404, "text/plain", "Asset not found".toByteArray())
        } else {
            // css/js/icon được trình duyệt đồng hồ cache 1 giờ; index.html luôn tải mới.
            val cache = if (cacheable) "Cache-Control: public, max-age=3600\r\n" else ""
            sendResponse(out, 200, contentType, bytes, extraHeaders = cache)
        }
    }
}
