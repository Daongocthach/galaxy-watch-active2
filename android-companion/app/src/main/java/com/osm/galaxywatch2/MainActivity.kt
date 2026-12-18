package com.osm.galaxywatch2

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.osm.galaxywatch2.databinding.ActivityMainBinding
import com.osm.galaxywatch2.databinding.DialogWatchSetupBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var bgService: MapBackgroundService? = null
    private var isBound = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { perms ->
        val granted = perms[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            perms[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (granted) {
            bgService?.startLocationTracking()
        }
    }

    private val uiListener = object : MapBackgroundService.UiListener {
        override fun onLocationUpdated(lat: Double, lon: Double, bearing: Float, hasFix: Boolean) {
            refreshPhoneMap()
        }

        override fun onZoomChangedFromWatch(newZoom: Int) {
            refreshPhoneMap()
        }

        override fun onWatchStatusChanged(statusText: String) {
            binding.tvStatus.text = statusText
        }

        override fun onFrameSent() {
            // Frame pushed to WatchHttpServer
        }
    }

    private val serviceConn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val svc = (service as MapBackgroundService.LocalBinder).getService()
            bgService = svc
            isBound = true
            svc.uiListener = uiListener
            binding.tvStatus.text = "Sẵn sàng: ${svc.watchBridge.serverUrl()}"
            ensureLocationPermissions()
            refreshPhoneMap()
            updateSyncButton()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bgService = null
            isBound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val intent = Intent(this, MapBackgroundService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        bindService(intent, serviceConn, Context.BIND_AUTO_CREATE)

        setupUi()
    }

    override fun onDestroy() {
        bgService?.uiListener = null
        if (isBound) {
            unbindService(serviceConn)
            isBound = false
        }
        super.onDestroy()
    }

    private fun setupUi() {
        binding.btnSearch.setOnClickListener { performSearch() }
        binding.etSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                performSearch()
                true
            } else {
                false
            }
        }

        binding.btnZoomIn.setOnClickListener {
            val svc = bgService ?: return@setOnClickListener
            if (svc.currentZoom < OsmTileFetcher.MAX_ZOOM) {
                svc.currentZoom++
                refreshPhoneMap()
                svc.pushOneFrame()
            }
        }

        binding.btnZoomOut.setOnClickListener {
            val svc = bgService ?: return@setOnClickListener
            if (svc.currentZoom > OsmTileFetcher.MIN_ZOOM) {
                svc.currentZoom--
                refreshPhoneMap()
                svc.pushOneFrame()
            }
        }

        binding.btnClearRoute.setOnClickListener {
            val svc = bgService ?: return@setOnClickListener
            svc.activeDestination = null
            svc.activeRoute = null
            binding.tvRouteInfo.visibility = View.GONE
            binding.btnClearRoute.visibility = View.GONE
            refreshPhoneMap()
            svc.pushOneFrame()
        }

        binding.btnToggleSync.setOnClickListener {
            val svc = bgService ?: return@setOnClickListener
            svc.setLiveSync(!svc.isLiveSync)
            updateSyncButton()
        }

        binding.btnWatchSetup.setOnClickListener { showWatchSetupDialog() }
    }

    private fun updateSyncButton() {
        val syncing = bgService?.isLiveSync == true
        binding.btnToggleSync.text = if (syncing) "Dừng Sync" else "Gửi lên Watch"
    }

    private fun refreshPhoneMap() {
        val svc = bgService ?: return
        binding.mapView.updateState(
            userLat = svc.currentLat,
            userLon = svc.currentLon,
            route = svc.activeRoute?.points.orEmpty(),
            destLat = svc.activeDestination?.lat,
            destLon = svc.activeDestination?.lon
        )
    }

    private fun performSearch() {
        val query = binding.etSearch.text?.toString()?.trim().orEmpty()
        val svc = bgService ?: return
        if (query.isBlank()) return

        lifecycleScope.launch {
            runCatching {
                OsmRouter.searchDestinations(query, nearLat = svc.currentLat, nearLon = svc.currentLon)
            }.onSuccess { results ->
                showSuggestions(results)
            }.onFailure { err ->
                Toast.makeText(this@MainActivity, "Lỗi tìm kiếm: ${err.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showSuggestions(results: List<OsmRouter.Destination>) {
        binding.suggestContainer.removeAllViews()
        if (results.isEmpty()) {
            binding.suggestContainer.visibility = View.GONE
            Toast.makeText(this, "Không tìm thấy địa điểm", Toast.LENGTH_SHORT).show()
            return
        }
        binding.suggestContainer.visibility = View.VISIBLE
        for (dest in results.take(5)) {
            val tv = TextView(this).apply {
                text = dest.fullName
                setTextColor(0xFFF8FAFC.toInt())
                textSize = 13f
                setPadding(12, 16, 12, 16)
                setOnClickListener {
                    binding.suggestContainer.visibility = View.GONE
                    selectDestination(dest)
                }
            }
            binding.suggestContainer.addView(tv)
        }
    }

    private fun selectDestination(dest: OsmRouter.Destination) {
        val svc = bgService ?: return
        lifecycleScope.launch {
            runCatching {
                val resolved = OsmRouter.resolveDestination(dest)
                val route = OsmRouter.fetchRoute(
                    fromLat = svc.currentLat,
                    fromLon = svc.currentLon,
                    toLat = resolved.lat,
                    toLon = resolved.lon,
                    mode = svc.travelMode
                )
                resolved to route
            }.onSuccess { (resolved, route) ->
                svc.activeDestination = resolved
                svc.activeRoute = route
                binding.tvRouteInfo.text = "${resolved.name} · ${OsmRouter.formatDistance(route.totalDistanceMeters)} · ${OsmRouter.formatDuration(route.durationSeconds)}"
                binding.tvRouteInfo.visibility = View.VISIBLE
                binding.btnClearRoute.visibility = View.VISIBLE
                refreshPhoneMap()
                svc.pushOneFrame()
            }.onFailure { err ->
                Toast.makeText(this@MainActivity, "Lỗi chỉ đường: ${err.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showWatchSetupDialog() {
        val svc = bgService ?: return
        val dlgBinding = DialogWatchSetupBinding.inflate(layoutInflater)
        dlgBinding.tvServerUrl.text = "Companion URL: ${svc.watchBridge.serverUrl()}"

        val prefs = getSharedPreferences("gw2", Context.MODE_PRIVATE)
        dlgBinding.etWatchIp.setText(prefs.getString("watch_ip", ""))

        dlgBinding.btnInstallWgt.setOnClickListener {
            val ip = dlgBinding.etWatchIp.text?.toString()?.trim().orEmpty()
            if (ip.isBlank()) {
                dlgBinding.tvInstallLog.text = "Vui lòng nhập IP của Galaxy Watch Active 2."
                return@setOnClickListener
            }
            prefs.edit().putString("watch_ip", ip).apply()
            dlgBinding.btnInstallWgt.isEnabled = false
            dlgBinding.tvInstallLog.text = "Bắt đầu cài đặt..."

            lifecycleScope.launch {
                val result = withContext(Dispatchers.IO) {
                    svc.watchBridge.installWgtOverSdb(ip) { msg ->
                        runOnUiThread { dlgBinding.tvInstallLog.text = msg }
                    }
                }
                dlgBinding.btnInstallWgt.isEnabled = true
                dlgBinding.tvInstallLog.text = result.fold(
                    onSuccess = { it },
                    onFailure = { "Thất bại: ${it.message}" }
                )
            }
        }

        AlertDialog.Builder(this)
            .setTitle("Galaxy Watch Active 2 Setup")
            .setView(dlgBinding.root)
            .setPositiveButton("Đóng", null)
            .show()
    }

    private fun ensureLocationPermissions() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            needed += Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed += Manifest.permission.POST_NOTIFICATIONS
        }
        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        } else {
            bgService?.startLocationTracking()
        }
    }
}
