package com.osm.galaxywatch2

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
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
        const val DEFAULT_LAT = 21.028511
        const val DEFAULT_LON = 105.804817
    }

    interface UiListener {
        fun onLocationUpdated(lat: Double, lon: Double, bearing: Float, hasFix: Boolean)
        fun onZoomChangedFromWatch(newZoom: Int)
        fun onWatchStatusChanged(statusText: String)
        fun onFrameSent()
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
    var hasRealGpsFix: Boolean = false

    var activeDestination: OsmRouter.Destination? = null
    var activeRoute: OsmRouter.RouteResult? = null
    var travelMode: OsmRouter.TravelMode = OsmRouter.TravelMode.DRIVING
    var isLiveSync: Boolean = false
        private set

    private lateinit var locationHelper: LocationHelper
    private var syncJob: Job? = null
    private var locationStarted = false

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
        watchBridge.start()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIF_ID, buildNotification("GW2 Maps đang chạy (${watchBridge.serverUrl()})"))
        return START_STICKY
    }

    override fun onDestroy() {
        syncJob?.cancel()
        locationHelper.stopUpdates()
        watchBridge.stop()
        serviceScope.cancel()
        super.onDestroy()
    }

    fun startLocationTracking() {
        if (locationStarted) return
        locationStarted = true
        locationHelper.startUpdates { loc ->
            currentLat = loc.latitude
            currentLon = loc.longitude
            if (loc.hasBearing()) currentBearing = loc.bearing
            hasRealGpsFix = true
            uiListener?.onLocationUpdated(currentLat, currentLon, currentBearing, true)
        }
    }

    fun setLiveSync(enabled: Boolean) {
        if (isLiveSync == enabled) return
        isLiveSync = enabled
        syncJob?.cancel()
        if (enabled) {
            startForeground(NOTIF_ID, buildNotification("Đang đồng bộ bản đồ lên Galaxy Watch Active 2"))
            syncJob = serviceScope.launch {
                while (isActive && isLiveSync) {
                    pushOneFrame()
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
            startForeground(NOTIF_ID, buildNotification("GW2 Maps sẵn sàng (${watchBridge.serverUrl()})"))
        }
    }

    fun pushOneFrame() {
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
                watchBridge.pushMapFrame(res.bitmap, navState)
                uiListener?.onFrameSent()
            }
        }
    }

    private fun buildNavState(): WatchHttpServer.NavState {
        val route = activeRoute ?: return WatchHttpServer.NavState()
        val updated = OsmRouter.progressAlong(route, currentLat, currentLon)?.route ?: route
        val turnSymbol = OsmRouter.turnSymbol(updated.turnCode)
        return WatchHttpServer.NavState(
            turnText = "$turnSymbol ${updated.distanceText}".trim(),
            streetText = updated.streetName,
            totalDistText = OsmRouter.formatDistance(updated.totalDistanceMeters),
            totalDurText = OsmRouter.formatDuration(updated.durationSeconds)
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
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("GW2 Maps Companion")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_dialog_map)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }
}
