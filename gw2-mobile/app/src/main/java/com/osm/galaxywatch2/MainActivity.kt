package com.osm.galaxywatch2

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var savedPlaces: SavedPlacesStore
    private var bgService: MapBackgroundService? = null
    private var isBound = false
    private var autocompleteJob: Job? = null

    private val clockHandler = Handler(Looper.getMainLooper())
    private val clockFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val clockTicker = object : Runnable {
        override fun run() {
            binding.tvWatchClock.text = clockFormat.format(Date())
            updateConnectionBadge()
            clockHandler.postDelayed(this, 5000L)
        }
    }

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
            updateSimButton()
            updateConnectionBadge()
        }

        override fun onFrameSent(
            bitmap: Bitmap,
            bytesCount: Int,
            zoom: Int,
            navState: WatchHttpServer.NavState
        ) {
            updateWatchPreview(bitmap, bytesCount, zoom, navState)
            updateConnectionBadge()
        }
    }

    private val serviceConn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val svc = (service as MapBackgroundService.LocalBinder).getService()
            bgService = svc
            isBound = true
            svc.uiListener = uiListener
            binding.tvStatus.text = "Galaxy Watch Active 2 · ${svc.watchBridge.serverUrl()}"
            ensureLocationPermissions()
            refreshPhoneMap()
            updateSyncButton()
            updateSimButton()
            updateFavoriteButton()
            updateConnectionBadge()
            val prevBmp = svc.latestPreviewBitmap
            if (prevBmp != null) {
                updateWatchPreview(prevBmp, svc.latestFrameBytes, svc.currentZoom, svc.latestNavState)
            } else {
                svc.pushOneFrame()
            }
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
        savedPlaces = SavedPlacesStore(this)

        val intent = Intent(this, MapBackgroundService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        bindService(intent, serviceConn, Context.BIND_AUTO_CREATE)

        setupUi()
        clockHandler.post(clockTicker)
    }

    override fun onDestroy() {
        clockHandler.removeCallbacks(clockTicker)
        bgService?.uiListener = null
        if (isBound) {
            unbindService(serviceConn)
            isBound = false
        }
        super.onDestroy()
    }

    private fun setupUi() {
        binding.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val q = s?.toString()?.trim().orEmpty()
                binding.btnClearSearch.visibility = if (q.isEmpty()) View.GONE else View.VISIBLE
                autocompleteJob?.cancel()
                if (q.length < 2) {
                    binding.cardSearchResults.visibility = View.GONE
                    return
                }
                autocompleteJob = lifecycleScope.launch {
                    delay(350L)
                    performSearch(silentErrors = true)
                }
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        binding.btnClearSearch.setOnClickListener {
            autocompleteJob?.cancel()
            binding.etSearch.setText("")
            binding.cardSearchResults.visibility = View.GONE
        }

        binding.btnHistory.setOnClickListener {
            dismissSearch()
            showSavedPlacesDialog()
        }

        binding.mapView.onMapTap = {
            dismissSearch()
        }

        binding.mapView.onLocationPicked = { lat, lon ->
            dismissSearch()
            handlePickedMapLocation(lat, lon)
        }

        binding.btnSearch.setOnClickListener {
            autocompleteJob?.cancel()
            performSearch(silentErrors = false)
        }
        binding.etSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                autocompleteJob?.cancel()
                performSearch(silentErrors = false)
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

        binding.btnRecenter.setOnClickListener {
            val svc = bgService
            if (svc?.isSimulating == true) {
                svc.setSimulation(false)
                updateSimButton()
            } else {
                svc?.restoreRealGpsPosition()
            }
            binding.mapView.recenterOnUser()
            refreshPhoneMap()
            svc?.pushOneFrame(force = true)
        }

        binding.btnSaveFavorite.setOnClickListener {
            val dest = bgService?.activeDestination ?: return@setOnClickListener
            val added = savedPlaces.toggleFavorite(dest)
            updateFavoriteButton()
            Toast.makeText(
                this,
                if (added) "Đã lưu vào Yêu thích" else "Đã bỏ khỏi Yêu thích",
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.btnClearRoute.setOnClickListener {
            val svc = bgService ?: return@setOnClickListener
            svc.setSimulation(false)
            svc.activeDestination = null
            svc.activeRoute = null
            binding.tvRouteInfo.text = "Bản đồ trực tiếp"
            binding.btnClearRoute.visibility = View.GONE
            binding.btnSaveFavorite.visibility = View.GONE
            binding.tvWatchTurn.visibility = View.GONE
            binding.tvWatchSummary.visibility = View.GONE
            binding.mapView.clearPickedLocation()
            updateSimButton()
            refreshPhoneMap()
            svc.pushOneFrame()
        }

        binding.btnToggleSync.setOnClickListener {
            val svc = bgService ?: return@setOnClickListener
            if (svc.isLiveSync && svc.isSimulating) {
                svc.setSimulation(false)
            }
            svc.setLiveSync(!svc.isLiveSync)
            updateSyncButton()
            updateSimButton()
            updateConnectionBadge()
        }

        binding.btnWatchSetup.setOnClickListener { showWatchSetupDialog() }

        binding.btnSimulate.setOnClickListener {
            val svc = bgService ?: return@setOnClickListener
            if (!svc.isSimulating && (svc.activeRoute == null || svc.activeRoute?.points.orEmpty().size < 2)) {
                Toast.makeText(this, "Hãy tìm và chọn điểm đến trước khi mô phỏng", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            svc.setSimulation(!svc.isSimulating)
            updateSyncButton()
            updateSimButton()
            updateConnectionBadge()
        }

        binding.tvStatus.setOnClickListener {
            val url = bgService?.watchBridge?.serverUrl() ?: return@setOnClickListener
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("GW2 Maps URL", url))
            Toast.makeText(this, "Đã copy: $url", Toast.LENGTH_SHORT).show()
        }
    }

    private fun dismissSearch() {
        autocompleteJob?.cancel()
        if (binding.cardSearchResults.visibility == View.VISIBLE) {
            binding.cardSearchResults.visibility = View.GONE
        }
        if (binding.etSearch.hasFocus()) {
            binding.etSearch.clearFocus()
        }
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(binding.etSearch.windowToken, 0)
    }

    private fun updateFavoriteButton() {
        val dest = bgService?.activeDestination
        if (dest == null || !dest.isResolved) {
            binding.btnSaveFavorite.visibility = View.GONE
            return
        }
        binding.btnSaveFavorite.visibility = View.VISIBLE
        val fav = savedPlaces.isFavorite(dest)
        binding.btnSaveFavorite.setIconResource(
            if (fav) R.drawable.ic_bookmark else R.drawable.ic_bookmark_border
        )
        binding.btnSaveFavorite.iconTint = ColorStateList.valueOf(
            if (fav) Color.parseColor("#F59E0B") else ContextCompat.getColor(this, R.color.text_secondary)
        )
    }

    private fun handlePickedMapLocation(lat: Double, lon: Double) {
        lifecycleScope.launch {
            val dest = OsmRouter.reverseGeocode(lat, lon)
            val svc = bgService
            val distText = if (svc != null) {
                " (${OsmRouter.formatDistance(OsmRouter.haversineMeters(svc.currentLat, svc.currentLon, lat, lon))})"
            } else {
                ""
            }
            val dialog = AlertDialog.Builder(this@MainActivity)
                .setTitle("Điểm đã chọn$distText")
                .setMessage("${dest.name}\n${dest.fullName}")
                .setPositiveButton("Chỉ đường") { _, _ ->
                    selectDestination(dest)
                }
                .setNeutralButton("Lưu yêu thích") { _, _ ->
                    if (!savedPlaces.isFavorite(dest)) {
                        savedPlaces.toggleFavorite(dest)
                    }
                    savedPlaces.addHistory(dest)
                    Toast.makeText(this@MainActivity, "Đã lưu \"${dest.name}\" vào Yêu thích", Toast.LENGTH_SHORT).show()
                    binding.mapView.clearPickedLocation()
                }
                .setNegativeButton("Hủy") { _, _ ->
                    binding.mapView.clearPickedLocation()
                }
                .setOnCancelListener {
                    binding.mapView.clearPickedLocation()
                }
                .create()
            showStyledDialog(dialog)
        }
    }

    private fun showSavedPlacesDialog() {
        val dp = resources.displayMetrics.density
        var showFavorites = false
        var dialogRef: AlertDialog? = null

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((16 * dp).toInt(), (12 * dp).toInt(), (16 * dp).toInt(), (8 * dp).toInt())
        }

        val tabsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val btnTabRecent = com.google.android.material.button.MaterialButton(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, (38 * dp).toInt(), 1f).apply {
                marginEnd = (6 * dp).toInt()
            }
            textSize = 12f
            cornerRadius = (19 * dp).toInt()
            insetTop = 0
            insetBottom = 0
        }
        val btnTabFav = com.google.android.material.button.MaterialButton(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, (38 * dp).toInt(), 1f)
            textSize = 12f
            cornerRadius = (19 * dp).toInt()
            insetTop = 0
            insetBottom = 0
        }
        tabsRow.addView(btnTabRecent)
        tabsRow.addView(btnTabFav)
        root.addView(tabsRow)

        val listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, (8 * dp).toInt(), 0, 0)
        }
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (340 * dp).toInt()
            )
            addView(listContainer)
        }
        root.addView(scroll)

        fun renderList() {
            val favs = savedPlaces.getFavorites()
            val recent = savedPlaces.getHistory()
            btnTabRecent.text = "Gần đây (${recent.size}/${SavedPlacesStore.MAX_HISTORY})"
            btnTabFav.text = "Yêu thích (${favs.size})"

            val activeBg = ColorStateList.valueOf(Color.parseColor("#2563EB"))
            val inactiveBg = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.inner_card_bg))
            val activeText = Color.WHITE
            val inactiveText = ContextCompat.getColor(this, R.color.text_primary)

            btnTabRecent.backgroundTintList = if (!showFavorites) activeBg else inactiveBg
            btnTabRecent.setTextColor(if (!showFavorites) activeText else inactiveText)
            btnTabFav.backgroundTintList = if (showFavorites) activeBg else inactiveBg
            btnTabFav.setTextColor(if (showFavorites) activeText else inactiveText)

            listContainer.removeAllViews()
            val items = if (showFavorites) favs else recent
            if (items.isEmpty()) {
                val empty = TextView(this).apply {
                    text = if (showFavorites) {
                        "Chưa có địa điểm yêu thích.\nChọn điểm đến rồi bấm biểu tượng lưu (Bookmark) hoặc nhấn giữ trên bản đồ."
                    } else {
                        "Chưa có lịch sử địa điểm nào."
                    }
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
                    textSize = 13f
                    gravity = Gravity.CENTER
                    setPadding((12 * dp).toInt(), (32 * dp).toInt(), (12 * dp).toInt(), (32 * dp).toInt())
                }
                listContainer.addView(empty)
                return
            }

            val svc = bgService
            for (dest in items) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding((8 * dp).toInt(), (10 * dp).toInt(), (4 * dp).toInt(), (10 * dp).toInt())
                }
                val textCol = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        dialogRef?.dismiss()
                        selectDestination(dest)
                    }
                }
                val distSuffix = if (svc != null) {
                    " · ${OsmRouter.formatDistance(OsmRouter.haversineMeters(svc.currentLat, svc.currentLon, dest.lat, dest.lon))}"
                } else {
                    ""
                }
                val tvTitle = TextView(this).apply {
                    text = (dest.name.ifBlank { dest.fullName }) + distSuffix
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                    textSize = 14f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                }
                val tvSub = TextView(this).apply {
                    text = dest.fullName
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
                    textSize = 12f
                    maxLines = 2
                }
                textCol.addView(tvTitle)
                textCol.addView(tvSub)

                val isFav = savedPlaces.isFavorite(dest)
                val btnFav = ImageButton(this).apply {
                    layoutParams = LinearLayout.LayoutParams((36 * dp).toInt(), (36 * dp).toInt())
                    setBackgroundColor(Color.TRANSPARENT)
                    setImageResource(if (isFav) R.drawable.ic_bookmark else R.drawable.ic_bookmark_border)
                    setColorFilter(
                        if (isFav) Color.parseColor("#F59E0B")
                        else ContextCompat.getColor(this@MainActivity, R.color.text_secondary)
                    )
                    contentDescription = "Yêu thích"
                    setOnClickListener {
                        savedPlaces.toggleFavorite(dest)
                        updateFavoriteButton()
                        renderList()
                    }
                }

                row.addView(textCol)
                row.addView(btnFav)

                if (!showFavorites) {
                    val btnDel = ImageButton(this).apply {
                        layoutParams = LinearLayout.LayoutParams((34 * dp).toInt(), (34 * dp).toInt())
                        setBackgroundColor(Color.TRANSPARENT)
                        setImageResource(R.drawable.ic_close)
                        setColorFilter(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
                        contentDescription = "Xóa khỏi lịch sử"
                        setOnClickListener {
                            savedPlaces.removeHistory(dest)
                            renderList()
                        }
                    }
                    row.addView(btnDel)
                }

                listContainer.addView(row)
                val divider = View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1)
                    setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.border_subtle))
                }
                listContainer.addView(divider)
            }
        }

        btnTabRecent.setOnClickListener {
            showFavorites = false
            renderList()
        }
        btnTabFav.setOnClickListener {
            showFavorites = true
            renderList()
        }

        renderList()
        val dialog = AlertDialog.Builder(this)
            .setTitle("Địa điểm đã lưu")
            .setView(root)
            .setPositiveButton("Đóng", null)
            .create()
        dialogRef = dialog
        showStyledDialog(dialog)
    }

    private fun showStyledDialog(dialog: AlertDialog) {
        dialog.window?.setBackgroundDrawableResource(R.drawable.bg_dialog_rounded)
        dialog.show()
    }

    private fun updateSimButton() {
        val sim = bgService?.isSimulating == true
        if (sim) {
            binding.btnSimulate.text = "Dừng MP"
            binding.btnSimulate.setTextColor(Color.WHITE)
            binding.btnSimulate.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#D97706"))
        } else {
            binding.btnSimulate.text = "Mô phỏng"
            binding.btnSimulate.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
            binding.btnSimulate.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
        }
    }

    private fun updateWatchPreview(
        bitmap: Bitmap,
        bytesCount: Int,
        zoom: Int,
        navState: WatchHttpServer.NavState
    ) {
        binding.ivWatchPreview.setImageBitmap(bitmap)
        val summary = listOf(navState.totalDistText, navState.totalDurText)
            .filter { it.isNotBlank() }
            .joinToString(" · ")
        if (summary.isNotBlank()) {
            binding.tvWatchSummary.text = summary
            binding.tvWatchSummary.visibility = View.VISIBLE
        } else {
            binding.tvWatchSummary.visibility = View.GONE
        }
        if (navState.speedLimitKmh > 0 || navState.speedKmh > 0) {
            binding.tvWatchSpeed.text = when {
                navState.isOverspeed && navState.speedLimitKmh > 0 ->
                    "${navState.speedKmh} km/h · QUÁ ${navState.speedLimitKmh}!"
                navState.speedLimitKmh > 0 ->
                    "${navState.speedKmh} km/h · Max ${navState.speedLimitKmh}"
                else ->
                    "${navState.speedKmh} km/h"
            }
            binding.tvWatchSpeed.setTextColor(
                Color.parseColor(if (navState.isOverspeed) "#DC2626" else "#1D4ED8")
            )
            binding.tvWatchSpeed.visibility = View.VISIBLE
        } else {
            binding.tvWatchSpeed.visibility = View.GONE
        }
        if (navState.turnText.isNotBlank()) {
            binding.tvWatchTurn.text = navState.turnText
            binding.tvWatchTurn.setTextColor(
                Color.parseColor(if (navState.isTurnUrgent) "#DC2626" else "#1D4ED8")
            )
            binding.tvWatchTurn.visibility = View.VISIBLE
        } else {
            binding.tvWatchTurn.visibility = View.GONE
        }
    }

    private fun updateSyncButton() {
        val syncing = bgService?.isLiveSync == true
        if (syncing) {
            binding.btnToggleSync.text = "DỪNG"
            binding.btnToggleSync.setIconResource(R.drawable.ic_stop)
            binding.btnToggleSync.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#DC2626"))
        } else {
            binding.btnToggleSync.text = "START"
            binding.btnToggleSync.setIconResource(R.drawable.ic_navigation)
            binding.btnToggleSync.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#2563EB"))
        }
    }

    private fun updateConnectionBadge() {
        val svc = bgService ?: return
        val watchActive = svc.watchBridge.isWatchRecentlyActive()
        when {
            watchActive -> {
                binding.tvConnBadge.text = "● Đã kết nối"
                binding.tvConnBadge.backgroundTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(this, R.color.badge_connected_bg)
                )
                binding.tvConnBadge.setTextColor(ContextCompat.getColor(this, R.color.badge_connected_text))
            }
            svc.isLiveSync -> {
                binding.tvConnBadge.text = "● Đang phát"
                binding.tvConnBadge.backgroundTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(this, R.color.badge_connecting_bg)
                )
                binding.tvConnBadge.setTextColor(ContextCompat.getColor(this, R.color.badge_connecting_text))
            }
            else -> {
                binding.tvConnBadge.text = "● Sẵn sàng"
                binding.tvConnBadge.backgroundTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(this, R.color.inner_card_bg)
                )
                binding.tvConnBadge.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            }
        }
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

    private fun performSearch(silentErrors: Boolean = false) {
        val query = binding.etSearch.text?.toString()?.trim().orEmpty()
        val svc = bgService ?: return
        if (query.isBlank()) return

        lifecycleScope.launch {
            runCatching {
                OsmRouter.searchDestinations(query, limit = 15, nearLat = svc.currentLat, nearLon = svc.currentLon)
            }.onSuccess { results ->
                showSuggestions(results, silentEmpty = silentErrors)
            }.onFailure { err ->
                if (!silentErrors) {
                    Toast.makeText(this@MainActivity, "Lỗi tìm kiếm: ${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun showSuggestions(results: List<OsmRouter.Destination>, silentEmpty: Boolean = false) {
        binding.suggestContainer.removeAllViews()
        if (results.isEmpty()) {
            binding.cardSearchResults.visibility = View.GONE
            if (!silentEmpty) {
                Toast.makeText(this, "Không tìm thấy địa điểm", Toast.LENGTH_SHORT).show()
            }
            return
        }
        val shown = results.take(15)
        binding.cardSearchResults.visibility = View.VISIBLE
        val lp = binding.scrollSearchResults.layoutParams
        lp.height = if (shown.size > 4) {
            (280 * resources.displayMetrics.density).toInt()
        } else {
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        }
        binding.scrollSearchResults.layoutParams = lp
        for (dest in shown) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(36, 22, 36, 22)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    autocompleteJob?.cancel()
                    binding.cardSearchResults.visibility = View.GONE
                    selectDestination(dest)
                }
            }
            val distSuffix = dest.distanceMeters?.let { " · ${OsmRouter.formatDistance(it)}" }.orEmpty()
            val title = TextView(this).apply {
                text = (dest.name.ifBlank { dest.fullName }) + distSuffix
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                textSize = 14f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            }
            val sub = TextView(this).apply {
                text = dest.fullName
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
                textSize = 12f
                maxLines = 2
            }
            row.addView(title)
            row.addView(sub)
            binding.suggestContainer.addView(row)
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
                savedPlaces.addHistory(resolved)
                binding.tvRouteInfo.text =
                    "${resolved.name} · ${OsmRouter.formatDistance(route.totalDistanceMeters)} · ${OsmRouter.formatDuration(route.durationSeconds)}"
                binding.btnClearRoute.visibility = View.VISIBLE
                updateFavoriteButton()
                dismissSearch()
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

        val dialog = AlertDialog.Builder(this)
            .setTitle("Galaxy Watch Active 2 Setup")
            .setView(dlgBinding.root)
            .setPositiveButton("Đóng", null)
            .create()
        showStyledDialog(dialog)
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
