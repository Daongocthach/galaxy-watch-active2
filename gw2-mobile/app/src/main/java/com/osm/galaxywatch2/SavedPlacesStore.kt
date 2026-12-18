package com.osm.galaxywatch2

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Lưu trữ bền (SharedPreferences) cho:
 * - Lịch sử địa điểm đã chọn: tối đa [MAX_HISTORY] (30) địa điểm, mới nhất ở đầu.
 * - Danh sách địa điểm yêu thích (Favorites).
 */
class SavedPlacesStore(context: Context) {

    companion object {
        const val MAX_HISTORY = 30
        private const val PREFS_NAME = "gw2_saved_places"
        private const val KEY_HISTORY = "history_json"
        private const val KEY_FAVORITES = "favorites_json"

        internal fun placeKey(lat: Double, lon: Double): String =
            String.format(Locale.US, "%.4f,%.4f", lat, lon)
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getHistory(): List<OsmRouter.Destination> = decodeList(prefs.getString(KEY_HISTORY, null))

    fun getFavorites(): List<OsmRouter.Destination> = decodeList(prefs.getString(KEY_FAVORITES, null))

    fun addHistory(dest: OsmRouter.Destination) {
        if (!dest.isResolved) return
        val key = placeKey(dest.lat, dest.lon)
        val updated = ArrayList<OsmRouter.Destination>(MAX_HISTORY + 1)
        updated.add(dest.copy(distanceMeters = null))
        for (item in getHistory()) {
            if (placeKey(item.lat, item.lon) != key) {
                updated.add(item)
            }
            if (updated.size >= MAX_HISTORY) break
        }
        prefs.edit().putString(KEY_HISTORY, encodeList(updated)).apply()
    }

    fun removeHistory(dest: OsmRouter.Destination) {
        val key = placeKey(dest.lat, dest.lon)
        val filtered = getHistory().filterNot { placeKey(it.lat, it.lon) == key }
        prefs.edit().putString(KEY_HISTORY, encodeList(filtered)).apply()
    }

    fun isFavorite(dest: OsmRouter.Destination?): Boolean {
        if (dest == null || !dest.isResolved) return false
        val key = placeKey(dest.lat, dest.lon)
        return getFavorites().any { placeKey(it.lat, it.lon) == key }
    }

    /** Đảo trạng thái yêu thích; trả về `true` nếu vừa thêm vào yêu thích, `false` nếu vừa bỏ. */
    fun toggleFavorite(dest: OsmRouter.Destination): Boolean {
        if (!dest.isResolved) return false
        val key = placeKey(dest.lat, dest.lon)
        val current = getFavorites()
        val exists = current.any { placeKey(it.lat, it.lon) == key }
        val updated = if (exists) {
            current.filterNot { placeKey(it.lat, it.lon) == key }
        } else {
            listOf(dest.copy(distanceMeters = null)) + current
        }
        prefs.edit().putString(KEY_FAVORITES, encodeList(updated)).apply()
        return !exists
    }

    private fun encodeList(list: List<OsmRouter.Destination>): String {
        val arr = JSONArray()
        for (d in list) {
            arr.put(
                JSONObject()
                    .put("lat", d.lat)
                    .put("lon", d.lon)
                    .put("name", d.name)
                    .put("fullName", d.fullName)
            )
        }
        return arr.toString()
    }

    private fun decodeList(raw: String?): List<OsmRouter.Destination> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val out = ArrayList<OsmRouter.Destination>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val lat = o.optDouble("lat", Double.NaN)
                val lon = o.optDouble("lon", Double.NaN)
                if (lat.isNaN() || lon.isNaN()) continue
                val name = o.optString("name", "")
                val full = o.optString("fullName", name)
                out.add(OsmRouter.Destination(lat = lat, lon = lon, name = name, fullName = full))
            }
            out
        }.getOrDefault(emptyList())
    }
}
