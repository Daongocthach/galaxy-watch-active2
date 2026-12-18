package com.osm.galaxywatch2

import android.content.Context
import android.graphics.Bitmap
import java.io.ByteArrayOutputStream

/**
 * Cầu nối tới Samsung Galaxy Watch Active 2:
 * - Chạy WatchHttpServer (:8765) để đồng hồ Tizen lấy ảnh bản đồ 360x360 JPEG + chỉ dẫn rẽ.
 * - Nhận lệnh từ vòng xoay (bezel) của đồng hồ (zoom_in / zoom_out).
 * - Cung cấp hàm cài đặt trực tiếp gói `osm_map_tizen.wgt` qua Wi-Fi SDB (cổng 26101).
 */
class WatchBridge(
    private val context: Context,
    private val onWatchCommand: (String) -> Unit
) {
    private val httpServer = WatchHttpServer(context, WatchHttpServer.DEFAULT_PORT, onWatchCommand)

    fun start() {
        httpServer.start()
    }

    fun stop() {
        httpServer.stop()
    }

    fun serverUrl(): String {
        val ip = WatchHttpServer.getLocalIpAddress() ?: "192.168.x.x"
        return "http://$ip:${WatchHttpServer.DEFAULT_PORT}"
    }

    fun isWatchRecentlyActive(): Boolean {
        val last = httpServer.lastWatchSeenMs
        return last > 0L && (System.currentTimeMillis() - last) < 10_000L
    }

    fun pushMapFrame(bitmap: Bitmap, navState: WatchHttpServer.NavState) {
        val baos = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 78, baos)
        httpServer.updateFrame(baos.toByteArray(), navState)
    }

    fun updateNavOnly(navState: WatchHttpServer.NavState) {
        httpServer.updateNavOnly(navState)
    }

    fun installWgtOverSdb(
        watchIp: String,
        onProgress: (String) -> Unit
    ): Result<String> {
        return SdbWatchInstaller.installBundledWgt(context, watchIp, onProgress = onProgress)
    }
}
