package com.osm.galaxywatch2

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.os.Binder
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class MapBackgroundService : Service() {

    companion object {
        private const val CHANNEL_ID = "gw2_map_sync"
        private const val NOTIF_ID = 2001
        const val ACTION_STOP = "com.osm.galaxywatch2.ACTION_STOP"
        const val DEFAULT_LAT = 21.028511
        const val DEFAULT_LON = 105.804817
        /** Ảnh nền 768px: còn ~150px dư quanh vùng nhìn thấy, vẽ lại sớm hơn một chút. */
        private const val CANVAS_REDRAW_PX = 130.0
        private const val CANVAS_LOOKAHEAD_PX = 60.0
    }

    interface UiListener {
        fun onLocationUpdated(lat: Double, lon: Double, bearing: Float, hasFix: Boolean)
        fun onZoomChangedFromWatch(newZoom: Int)
        fun onWatchStatusChanged(statusText: String)
        fun onFrameSent(bitmap: Bitmap, bytesCount: Int, zoom: Int, navState: WatchHttpServer.NavState)
    }

    inner class LocalBinder : Binder() {
        fun getService(): MapBackgroundService = this@MapBackgroundService
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    lateinit var watchBridge: WatchBridge
        private set

    var uiListener: UiListener? = null
    var currentZoom: Int = OsmTileFetcher.DEFAULT_ZOOM
    var currentLat: Double = DEFAULT_LAT
    var currentLon: Double = DEFAULT_LON
    var currentBearing: Float = 0f
    var currentSpeedKmh: Int = 0
    /** Giới hạn tốc độ thật của đoạn đường (biển OSM); 0 = không có biển => đồng hồ không hiện. */
    var currentSpeedLimitKmh: Int = 0
    var hasRealGpsFix: Boolean = false
    private var realGpsLat: Double = DEFAULT_LAT
    private var realGpsLon: Double = DEFAULT_LON
    private var realGpsBearing: Float = 0f
    private var realGpsSpeedKmh: Int = 0
    private var speedLimitJob: Job? = null

    var activeDestination: OsmRouter.Destination? = null
    var activeRoute: OsmRouter.RouteResult? = null
    var travelMode: OsmRouter.TravelMode = OsmRouter.TravelMode.DRIVING
    var isLiveSync: Boolean = false
        private set
    var isSimulating: Boolean = false
        private set
    var latestPreviewBitmap: Bitmap? = null
        private set
    var latestFrameBytes: Int = 0
        private set
    var latestNavState: WatchHttpServer.NavState = WatchHttpServer.NavState()
        private set

    private lateinit var locationHelper: LocationHelper
    private var syncJob: Job? = null
    private var simJob: Job? = null
    private var locationStarted = false

    // Chống render trùng: chỉ một khung được render tại một thời điểm; yêu cầu đến trong lúc
    // đang render sẽ gộp thành đúng một lần render tiếp theo.
    private var frameInFlight = false
    private var framePending = false
    private var lastFrameKey: String? = null

    // Ảnh nền lớn cho đồng hồ (đồng hồ tự trượt/xoay mượt trên ảnh này).
    private var canvasInFlight = false
    private var canvasPending = false
    private var canvasZoom = -1
    private var canvasCenterX = 0.0
    private var canvasCenterY = 0.0
    private var canvasRouteKey = 0

    override fun onCreate() {
        super.onCreate()
        OsmTileFetcher.init(cacheDir)
        locationHelper = LocationHelper(this)
        createNotificationChannel()

        watchBridge = WatchBridge(this) { cmd ->
            serviceScope.launch {
                when (cmd) {
                    "zoom_in" -> {
                        if (currentZoom < OsmTileFetcher.MAX_ZOOM) {
                            currentZoom++
                            uiListener?.onZoomChangedFromWatch(currentZoom)
                            pushOneFrame()
                        }
                    }
                    "zoom_out" -> {
                        if (currentZoom > OsmTileFetcher.MIN_ZOOM) {
                            currentZoom--
                            uiListener?.onZoomChangedFromWatch(currentZoom)
                            pushOneFrame()
                        }
                    }
                }
            }
        }
        watchBridge.onWatchConnected = {
            // Đồng hồ vừa mở trang / kết nối lại: đẩy ngay khung mới nhất (bỏ qua chống trùng).
            serviceScope.launch { pushOneFrame(force = true) }
        }
        watchBridge.start()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutdownService()
            return START_NOT_STICKY
        }
        startForegroundSafely("GW2 Maps đang chạy (${watchBridge.serverUrl()})")
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        shutdownService()
        super.onTaskRemoved(rootIntent)
    }

    private fun shutdownService() {
        isLiveSync = false
        isSimulating = false
        simJob?.cancel()
        syncJob?.cancel()
        locationHelper.stopUpdates()
        locationStarted = false
        watchBridge.stop()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    private fun startForegroundSafely(message: String) {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (hasLocationPermission()) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(message), type)
    }

    override fun onDestroy() {
        simJob?.cancel()
        syncJob?.cancel()
        locationHelper.stopUpdates()
        watchBridge.stop()
        serviceScope.cancel()
        super.onDestroy()
    }

    fun startLocationTracking() {
        if (locationStarted || !hasLocationPermission()) return
        locationStarted = true
        startForegroundSafely(
            if (isLiveSync) "Đang đồng bộ bản đồ lên Galaxy Watch Active 2"
            else "GW2 Maps đang chạy (${watchBridge.serverUrl()})"
        )
        // GPS mỗi 1s, không lọc khoảng cách: đồng hồ cần mẫu đều đặn để nội suy mượt.
        locationHelper.startUpdates(minTimeMs = 1_000L, minDistanceM = 0f) { loc ->
            realGpsLat = loc.latitude
            realGpsLon = loc.longitude
            // Khi đứng yên hướng GPS nhảy lung tung => chỉ nhận hướng khi đang di chuyển (> 1 m/s).
            if (loc.hasBearing() && (!loc.hasSpeed() || loc.speed > 1f)) realGpsBearing = loc.bearing
            realGpsSpeedKmh = if (loc.hasSpeed()) (loc.speed * 3.6f).toInt().coerceAtLeast(0) else 0
            val firstFix = !hasRealGpsFix
            hasRealGpsFix = true
            if (isSimulating) return@startUpdates
            currentLat = realGpsLat
            currentLon = realGpsLon
            currentBearing = realGpsBearing
            currentSpeedKmh = realGpsSpeedKmh
            refreshSpeedLimitIfNeeded(currentLat, currentLon)
            uiListener?.onLocationUpdated(currentLat, currentLon, currentBearing, true)
            // Mỗi lần có GPS đều gửi vị trí cho đồng hồ (rẻ); ảnh chỉ render khi thực sự đổi.
            pushOneFrame(force = firstFix)
        }
    }

    fun setLiveSync(enabled: Boolean) {
        if (isLiveSync == enabled) return
        isLiveSync = enabled
        syncJob?.cancel()
        if (enabled) {
            startForegroundSafely("Đang đồng bộ bản đồ lên Galaxy Watch Active 2")
            syncJob = serviceScope.launch {
                while (isActive && isLiveSync) {
                    // Chỉ render khi đồng hồ đang mở trang; khung trùng (đứng yên) sẽ bị bỏ qua.
                    if (watchBridge.isWatchRecentlyActive()) pushOneFrame()
                    val status = if (watchBridge.isWatchRecentlyActive()) {
                        "Watch đang kết nối (${watchBridge.serverUrl()})"
                    } else {
                        "Đang phát tại ${watchBridge.serverUrl()}"
                    }
                    uiListener?.onWatchStatusChanged(status)
                    delay(1500L)
                }
            }
        } else {
            startForegroundSafely("GW2 Maps sẵn sàng (${watchBridge.serverUrl()})")
        }
    }

    fun setSimulation(enabled: Boolean) {
        if (!enabled) {
            val wasSim = isSimulating
            isSimulating = false
            simJob?.cancel()
            simJob = null
            if (wasSim) {
                restoreRealGpsPosition()
            }
            uiListener?.onWatchStatusChanged("Galaxy Watch Active 2 · ${watchBridge.serverUrl()}")
            return
        }
        val pts = activeRoute?.points
        if (pts == null || pts.size < 2) {
            isSimulating = false
            return
        }
        simJob?.cancel()
        isSimulating = true
        if (!isLiveSync) setLiveSync(true)

        // Nội suy các điểm cách đều ~8m, mỗi 500ms (~58 km/h) — đồng hồ nội suy tiếp giữa các điểm.
        val densePoints = buildDenseRoutePoints(pts, stepMeters = 8.0)
        simJob = serviceScope.launch {
            for (i in 0 until densePoints.size) {
                if (!isActive || !isSimulating) break
                val cur = densePoints[i]
                val next = densePoints.getOrNull(i + 1)
                currentLat = cur.first
                currentLon = cur.second
                if (next != null) {
                    currentBearing = computeBearing(cur.first, cur.second, next.first, next.second)
                }
                // Tốc độ mô phỏng dao động quanh giới hạn đường (38..62 km/h) để test cả cảnh báo quá tốc độ
                currentSpeedKmh = 42 + ((i * 5) % 22)
                refreshSpeedLimitIfNeeded(currentLat, currentLon)
                uiListener?.onLocationUpdated(currentLat, currentLon, currentBearing, true)
                pushOneFrame()
                uiListener?.onWatchStatusChanged("Đang mô phỏng (${i + 1}/${densePoints.size}) · ${watchBridge.serverUrl()}")
                delay(500L)
            }
            if (isActive && isSimulating) {
                isSimulating = false
                restoreRealGpsPosition()
                uiListener?.onWatchStatusChanged("Mô phỏng: Đã đến đích! · ${watchBridge.serverUrl()}")
            }
        }
    }

    fun restoreRealGpsPosition() {
        if (hasRealGpsFix) {
            currentLat = realGpsLat
            currentLon = realGpsLon
            currentBearing = realGpsBearing
            currentSpeedKmh = realGpsSpeedKmh
        } else {
            currentBearing = 0f
            currentSpeedKmh = 0
        }
        refreshSpeedLimitIfNeeded(currentLat, currentLon)
        uiListener?.onLocationUpdated(currentLat, currentLon, currentBearing, hasRealGpsFix)
        pushOneFrame()
    }

    private fun buildDenseRoutePoints(
        pts: List<Pair<Double, Double>>,
        stepMeters: Double
    ): List<Pair<Double, Double>> {
        val out = ArrayList<Pair<Double, Double>>(pts.size * 2)
        out.add(pts.first())
        for (i in 0 until pts.size - 1) {
            val (lat1, lon1) = pts[i]
            val (lat2, lon2) = pts[i + 1]
            val dist = OsmRouter.haversineMeters(lat1, lon1, lat2, lon2)
            val steps = kotlin.math.max(1, (dist / stepMeters).toInt())
            for (s in 1..steps) {
                val t = s.toDouble() / steps
                out.add((lat1 + (lat2 - lat1) * t) to (lon1 + (lon2 - lon1) * t))
            }
        }
        return out
    }

    private fun computeBearing(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Float {
        val rLat1 = Math.toRadians(lat1)
        val rLat2 = Math.toRadians(lat2)
        val dLon = Math.toRadians(lon2 - lon1)
        val y = kotlin.math.sin(dLon) * kotlin.math.cos(rLat2)
        val x = kotlin.math.cos(rLat1) * kotlin.math.sin(rLat2) -
            kotlin.math.sin(rLat1) * kotlin.math.cos(rLat2) * kotlin.math.cos(dLon)
        val brng = Math.toDegrees(kotlin.math.atan2(y, x))
        return ((brng + 360.0) % 360.0).toFloat()
    }

    /** Khoá nhận diện khung: làm tròn ~1m và 2° để bỏ qua render khi không có gì thay đổi. */
    private fun frameKey(): String {
        val route = activeRoute
        return buildString {
            append(Math.round(currentLat * 1e5)).append(',')
            append(Math.round(currentLon * 1e5)).append(',')
            append(currentZoom).append(',')
            append(Math.round(currentBearing / 2f)).append(',')
            append(System.identityHashCode(route)).append(',')
            append(route?.points?.size ?: 0)
        }
    }

    /**
     * Gửi vị trí hiện tại cho đồng hồ và render ảnh nền mới nếu cần:
     * đổi zoom, đổi lộ trình, hoặc người dùng đã đi xa tâm ảnh > [CANVAS_REDRAW_PX].
     */
    private fun updateWatchPose(forceCanvas: Boolean) {
        val (x, y) = OsmTileFetcher.worldPx(currentLat, currentLon, currentZoom)
        watchBridge.updatePose(
            WatchHttpServer.Pose(currentZoom, x, y, currentBearing, currentSpeedKmh / 3.6f)
        )
        if (!forceCanvas && !watchBridge.isWatchRecentlyActive()) return
        val routeKey = System.identityHashCode(activeRoute)
        val drift = kotlin.math.hypot(x - canvasCenterX, y - canvasCenterY)
        val need = forceCanvas || canvasZoom != currentZoom || routeKey != canvasRouteKey ||
            drift > CANVAS_REDRAW_PX
        if (!need) return
        if (canvasInFlight) {
            canvasPending = true
            return
        }
        canvasInFlight = true
        // Đặt tâm ảnh lệch về phía trước hướng đi để nhìn được xa hơn phía trước.
        val rad = Math.toRadians(currentBearing.toDouble())
        val cx = x + kotlin.math.sin(rad) * CANVAS_LOOKAHEAD_PX
        val cy = y - kotlin.math.cos(rad) * CANVAS_LOOKAHEAD_PX
        val zoom = currentZoom
        val routePts = activeRoute?.points.orEmpty()
        serviceScope.launch {
            runCatching {
                val c = OsmTileFetcher.renderCanvas(cx, cy, zoom, routePts)
                watchBridge.updateCanvas(c.jpegBytes, c.zoom, c.originX, c.originY, c.sizePx)
                canvasZoom = zoom
                canvasCenterX = cx
                canvasCenterY = cy
                canvasRouteKey = routeKey
            }.onFailure { err ->
                android.util.Log.e("MapBackgroundService", "renderCanvas failed", err)
            }
            canvasInFlight = false
            if (canvasPending) {
                canvasPending = false
                updateWatchPose(forceCanvas = false)
            }
        }
    }

    fun pushOneFrame(force: Boolean = false) {
        updateWatchPose(forceCanvas = force)
        if (frameInFlight) {
            framePending = true
            return
        }
        val key = frameKey()
        if (!force && key == lastFrameKey) {
            // Vị trí/zoom không đổi: chỉ cập nhật chỉ dẫn, không render lại ảnh.
            val nav = buildNavState()
            if (nav != latestNavState) {
                latestNavState = nav
                watchBridge.updateNavOnly(nav)
            }
            return
        }
        frameInFlight = true
        serviceScope.launch {
            runCatching {
                val routePts = activeRoute?.points.orEmpty()
                val res = OsmTileFetcher.fetchTile(
                    lat = currentLat,
                    lon = currentLon,
                    zoom = currentZoom,
                    bearingDegrees = currentBearing,
                    routePoints = routePts
                )
                val navState = buildNavState()
                latestPreviewBitmap = res.bitmap
                latestFrameBytes = res.pngBytesCount
                latestNavState = navState
                watchBridge.pushMapFrame(res.jpegBytes, navState)
                lastFrameKey = key
                uiListener?.onFrameSent(res.bitmap, res.pngBytesCount, currentZoom, navState)
            }.onFailure { err ->
                android.util.Log.e("MapBackgroundService", "pushOneFrame failed", err)
            }
            frameInFlight = false
            if (framePending) {
                framePending = false
                pushOneFrame()
            }
        }
    }

    /** Mỗi lần có vị trí: tra cục bộ đường gần nhất; chỉ gọi mạng khi vào ô (~220m) mới. */
    private fun refreshSpeedLimitIfNeeded(lat: Double, lon: Double) {
        OsmRouter.cachedSpeedLimitKmh(lat, lon)?.let {
            currentSpeedLimitKmh = it
            return
        }
        if (speedLimitJob?.isActive == true) return
        speedLimitJob = serviceScope.launch {
            OsmRouter.fetchSpeedLimitKmh(lat, lon)?.let { currentSpeedLimitKmh = it }
        }
    }

    private fun buildNavState(): WatchHttpServer.NavState {
        val speed = currentSpeedKmh
        val limit = currentSpeedLimitKmh
        val overspeed = limit > 0 && speed > limit
        val route = activeRoute ?: return WatchHttpServer.NavState(
            speedKmh = speed,
            speedLimitKmh = limit,
            isOverspeed = overspeed
        )
        val updated = OsmRouter.progressAlong(route, currentLat, currentLon)?.route ?: route
        val vnTurn = OsmRouter.turnVietnamese(updated.turnCode)
        val isArrive = updated.turnCode.equals("arrive", ignoreCase = true) || updated.turnCode.equals("A", ignoreCase = true)
        val turnText = if (isArrive) {
            "Đến đích (${updated.distanceText})"
        } else {
            "${updated.distanceText} $vnTurn".trim()
        }
        val distVal = Regex("""^(\d+)""").find(updated.distanceText)?.groupValues?.get(1)?.toIntOrNull()
        val urgent = !updated.distanceText.contains("km", ignoreCase = true) && (distVal != null && distVal <= 200)
        return WatchHttpServer.NavState(
            turnText = turnText,
            streetText = updated.streetName,
            totalDistText = OsmRouter.formatDistance(updated.totalDistanceMeters),
            totalDurText = OsmRouter.formatDuration(updated.durationSeconds),
            speedKmh = speed,
            speedLimitKmh = limit,
            isOverspeed = overspeed,
            isTurnUrgent = urgent
        )
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Galaxy Watch 2 Map Sync",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, MapBackgroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("GW2 Maps Companion")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_dialog_map)
            .setContentIntent(openIntent)
            .addAction(0, "Tắt", stopIntent)
            .setOngoing(true)
            .build()
    }
}
