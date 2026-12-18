package com.osm.galaxywatch2

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

object OsmRouter {

    /** [googleMode]: travelMode của Google Routes API. */
    enum class TravelMode(val googleMode: String, val label: String) {
        DRIVING("DRIVE", "Ô tô / Xe máy"),
        FOOT("WALK", "Đi bộ")
    }

    /**
     * Điểm đến. Kết quả gợi ý từ Google Places Autocomplete chỉ có [placeId] (lat/lon = NaN)
     * cho tới khi gọi [resolveDestination] (Place Details).
     */
    data class Destination(
        val lat: Double,
        val lon: Double,
        val name: String,
        val fullName: String = name,
        val placeId: String? = null,
        val distanceMeters: Double? = null
    ) {
        val isResolved: Boolean get() = !lat.isNaN() && !lon.isNaN()
    }

    data class RouteStep(
        val turnCode: String,
        val instruction: String,
        val streetName: String,
        val distanceMeters: Double,
        val durationSeconds: Double
    )

    data class RouteResult(
        val points: List<Pair<Double, Double>>,
        val turnCode: String,
        val distanceText: String,
        val streetName: String,
        val totalDistanceMeters: Double,
        val durationSeconds: Double = 0.0,
        val steps: List<RouteStep> = emptyList()
    )

    /**
     * Lấy tọa độ cho một gợi ý Google Places (Place Details). Điểm đã có tọa độ thì trả lại nguyên.
     */
    suspend fun resolveDestination(dest: Destination): Destination {
        if (dest.isResolved) return dest
        val placeId = dest.placeId ?: throw IOException("Địa điểm không có tọa độ")
        val detail = withContext(Dispatchers.IO) { GoogleMapsApi.placeDetails(placeId) }
        return dest.copy(
            lat = detail.lat,
            lon = detail.lon,
            name = dest.name.ifBlank { detail.name },
            fullName = detail.address.ifBlank { dest.fullName }
        )
    }

    // Khung tọa độ bao 3 tỉnh: TP. Hồ Chí Minh, Bình Dương, Bà Rịa - Vũng Tàu
    private const val REGION_MIN_LAT = 10.30
    private const val REGION_MAX_LAT = 11.55
    private const val REGION_MIN_LON = 106.30
    private const val REGION_MAX_LON = 107.62

    fun isInTargetRegion(lat: Double, lon: Double): Boolean =
        lat in REGION_MIN_LAT..REGION_MAX_LAT && lon in REGION_MIN_LON..REGION_MAX_LON

    /**
     * Tìm tối đa [limit] địa điểm bằng Google Places Autocomplete trong khu vực TP.HCM, Bình Dương, BR-VT.
     * Kết quả chưa có tọa độ (trừ khi nhập trực tiếp "lat, lon"); gọi [resolveDestination] trước khi chỉ đường.
     */
    suspend fun searchDestinations(
        query: String,
        limit: Int = 5,
        nearLat: Double? = null,
        nearLon: Double? = null
    ): List<Destination> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            throw IOException("Hãy nhập tên địa điểm hoặc tọa độ lat,lon")
        }
        val coordMatch = Regex("""^\s*(-?\d+(?:\.\d+)?)\s*[, ]\s*(-?\d+(?:\.\d+)?)\s*$""")
            .matchEntire(trimmed)
        if (coordMatch != null) {
            val lat = coordMatch.groupValues[1].toDouble()
            val lon = coordMatch.groupValues[2].toDouble()
            val label = String.format(Locale.US, "%.4f, %.4f", lat, lon)
            return@withContext listOf(Destination(lat, lon, label, label))
        }

        val maxResults = limit.coerceIn(1, 20)
        if (GoogleMapsApi.apiKey.isNotBlank()) {
            val googleResults = runCatching {
                GoogleMapsApi.autocomplete(
                    input = trimmed,
                    originLat = nearLat,
                    originLon = nearLon,
                    south = REGION_MIN_LAT,
                    west = REGION_MIN_LON,
                    north = REGION_MAX_LAT,
                    east = REGION_MAX_LON
                )
            }.getOrNull()
            if (!googleResults.isNullOrEmpty()) {
                return@withContext googleResults.take(maxResults).map { p ->
                    Destination(
                        lat = Double.NaN,
                        lon = Double.NaN,
                        name = p.mainText,
                        fullName = listOf(p.mainText, p.secondaryText).filter { it.isNotBlank() }
                            .joinToString(", ").ifEmpty { p.description },
                        placeId = p.placeId,
                        distanceMeters = p.distanceMeters
                    )
                }
            }
        }

        val merged = coroutineScope {
            val photonDeferred = async {
                runCatching { searchPhoton(trimmed, maxResults, nearLat, nearLon) }.getOrDefault(emptyList())
            }
            val nomDeferred = async {
                runCatching { searchNominatim(trimmed, maxResults, nearLat, nearLon) }.getOrDefault(emptyList())
            }
            val combined = photonDeferred.await() + nomDeferred.await()
            val dedup = LinkedHashMap<String, Destination>()
            for (d in combined.sortedBy { it.distanceMeters ?: Double.MAX_VALUE }) {
                val key = String.format(Locale.US, "%.4f,%.4f", d.lat, d.lon)
                if (!dedup.containsKey(key)) {
                    dedup[key] = d
                }
            }
            dedup.values.take(maxResults)
        }
        if (merged.isEmpty()) {
            throw IOException("Không tìm thấy \"$trimmed\"")
        }
        merged
    }

    private fun searchPhoton(
        query: String,
        limit: Int,
        nearLat: Double?,
        nearLon: Double?
    ): List<Destination> {
        val enc = URLEncoder.encode(query, "UTF-8")
        val fetchLimit = (limit * 3).coerceIn(12, 20)
        val sb = StringBuilder("https://photon.komoot.io/api/?q=").append(enc).append("&limit=").append(fetchLimit)
        if (nearLat != null && nearLon != null) {
            sb.append(String.format(Locale.US, "&lat=%.5f&lon=%.5f&location_bias_scale=0.8", nearLat, nearLon))
        }
        val root = JSONObject(httpGetText(sb.toString()))
        val features = root.optJSONArray("features") ?: return emptyList()
        val out = ArrayList<Destination>(features.length())
        for (i in 0 until features.length()) {
            val f = features.getJSONObject(i)
            val props = f.optJSONObject("properties") ?: continue
            val coords = f.optJSONObject("geometry")?.optJSONArray("coordinates") ?: continue
            if (coords.length() < 2) continue
            val lon = coords.optDouble(0, Double.NaN)
            val lat = coords.optDouble(1, Double.NaN)
            if (lat.isNaN() || lon.isNaN()) continue
            val cc = props.optString("countrycode", "")
            if (cc.isNotBlank() && !cc.equals("VN", ignoreCase = true)) continue

            val name = props.optString("name").ifBlank { props.optString("street") }.ifBlank { query }
            val parts = listOf(
                props.optString("street"),
                props.optString("locality"),
                props.optString("district"),
                props.optString("city"),
                props.optString("state"),
                props.optString("country")
            ).filter { it.isNotBlank() && !it.equals(name, ignoreCase = true) }.distinct()
            val fullName = if (parts.isEmpty()) name else "$name, ${parts.joinToString(", ")}"
            val dist = if (nearLat != null && nearLon != null) {
                haversineMeters(nearLat, nearLon, lat, lon)
            } else {
                null
            }
            out.add(
                Destination(
                    lat = lat,
                    lon = lon,
                    name = name,
                    fullName = fullName,
                    placeId = null,
                    distanceMeters = dist
                )
            )
        }
        return out.sortedBy { it.distanceMeters ?: Double.MAX_VALUE }.take(limit)
    }

    private fun searchNominatim(
        query: String,
        limit: Int,
        nearLat: Double?,
        nearLon: Double?
    ): List<Destination> {
        val enc = URLEncoder.encode(query, "UTF-8")
        val url = "https://nominatim.openstreetmap.org/search?format=json&addressdetails=1&countrycodes=vn&limit=$limit&q=$enc"
        val body = httpGetText(url)
        val arr = JSONArray(body)
        val out = ArrayList<Destination>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val lat = obj.optString("lat").toDoubleOrNull() ?: continue
            val lon = obj.optString("lon").toDoubleOrNull() ?: continue
            val display = obj.optString("display_name", query)
            val name = obj.optString("name").ifBlank { display.substringBefore(",").trim() }
            val dist = if (nearLat != null && nearLon != null) {
                haversineMeters(nearLat, nearLon, lat, lon)
            } else {
                null
            }
            out.add(
                Destination(
                    lat = lat,
                    lon = lon,
                    name = name,
                    fullName = display,
                    placeId = null,
                    distanceMeters = dist
                )
            )
        }
        return out.sortedBy { it.distanceMeters ?: Double.MAX_VALUE }
    }

    /** Lấy tên địa điểm/đường từ tọa độ (dùng khi người dùng nhấn giữ chọn điểm trên bản đồ). */
    suspend fun reverseGeocode(lat: Double, lon: Double): Destination = withContext(Dispatchers.IO) {
        val fallbackLabel = String.format(Locale.US, "%.5f, %.5f", lat, lon)
        runCatching {
            val url = String.format(
                Locale.US,
                "https://nominatim.openstreetmap.org/reverse?format=json&lat=%.6f&lon=%.6f&zoom=18&addressdetails=1",
                lat, lon
            )
            val obj = JSONObject(httpGetText(url))
            val display = obj.optString("display_name").ifBlank { fallbackLabel }
            val name = obj.optString("name").ifBlank {
                display.substringBefore(",").trim().ifBlank { fallbackLabel }
            }
            Destination(lat = lat, lon = lon, name = name, fullName = display)
        }.getOrElse {
            Destination(lat = lat, lon = lon, name = "Điểm đã chọn", fullName = fallbackLabel)
        }
    }

    /**
     * Tính lộ trình nhanh nhất (Google Routes API).
     */
    suspend fun fetchRoute(
        fromLat: Double,
        fromLon: Double,
        toLat: Double,
        toLon: Double,
        mode: TravelMode = TravelMode.DRIVING
    ): RouteResult = fetchRoutes(fromLat, fromLon, toLat, toLon, mode).first()

    /**
     * Tính danh sách lộ trình (tối đa 3 phương án, tuyến đầu tiên là tuyến Google đề xuất) từ Google Routes API.
     */
    suspend fun fetchRoutes(
        fromLat: Double,
        fromLon: Double,
        toLat: Double,
        toLon: Double,
        mode: TravelMode = TravelMode.DRIVING,
        economy: Boolean = false
    ): List<RouteResult> = withContext(Dispatchers.IO) {
        if (GoogleMapsApi.apiKey.isNotBlank()) {
            val googleRoutes = runCatching {
                GoogleMapsApi.computeRoutes(fromLat, fromLon, toLat, toLon, mode.googleMode, economy)
            }.getOrNull()
            if (!googleRoutes.isNullOrEmpty()) {
                return@withContext googleRoutes.take(3).map { toRouteResult(it) }
            }
        }
        val osrmRoutes = fetchOsrmRoutes(fromLat, fromLon, toLat, toLon, mode)
        if (osrmRoutes.isEmpty()) {
            throw IOException("Không tìm thấy đường đi phù hợp")
        }
        osrmRoutes
    }

    private fun fetchOsrmRoutes(
        fromLat: Double,
        fromLon: Double,
        toLat: Double,
        toLon: Double,
        mode: TravelMode
    ): List<RouteResult> {
        val profile = if (mode == TravelMode.FOOT) "foot" else "driving"
        val url = String.format(
            Locale.US,
            "https://router.project-osrm.org/route/v1/%s/%.6f,%.6f;%.6f,%.6f?overview=full&geometries=geojson&steps=true",
            profile, fromLon, fromLat, toLon, toLat
        )
        val root = JSONObject(httpGetText(url))
        val routes = root.optJSONArray("routes") ?: return emptyList()
        val result = ArrayList<RouteResult>(routes.length())
        for (i in 0 until routes.length().coerceAtMost(3)) {
            val r = routes.getJSONObject(i)
            val totalDist = r.optDouble("distance", 0.0)
            val totalDur = r.optDouble("duration", 0.0)
            val coords = r.optJSONObject("geometry")?.optJSONArray("coordinates")
            val pts = ArrayList<Pair<Double, Double>>()
            if (coords != null) {
                for (j in 0 until coords.length()) {
                    val c = coords.getJSONArray(j)
                    pts.add(c.getDouble(1) to c.getDouble(0))
                }
            }
            val parsedSteps = ArrayList<RouteStep>()
            val legs = r.optJSONArray("legs")
            if (legs != null && legs.length() > 0) {
                val steps = legs.getJSONObject(0).optJSONArray("steps")
                if (steps != null) {
                    for (sIdx in 0 until steps.length()) {
                        val st = steps.getJSONObject(sIdx)
                        val man = st.optJSONObject("maneuver")
                        val mType = man?.optString("type").orEmpty()
                        val mMod = man?.optString("modifier").orEmpty()
                        val turnCode = when {
                            mType == "arrive" -> "A"
                            mMod.contains("left") -> "L"
                            mMod.contains("right") -> "R"
                            mMod.contains("uturn") -> "U"
                            else -> "S"
                        }
                        val street = st.optString("name").orEmpty()
                        val dist = st.optDouble("distance", 0.0)
                        val dur = st.optDouble("duration", 0.0)
                        parsedSteps.add(
                            RouteStep(
                                turnCode = turnCode,
                                instruction = if (street.isNotBlank()) street else turnSymbol(turnCode),
                                streetName = street,
                                distanceMeters = dist,
                                durationSeconds = dur
                            )
                        )
                    }
                }
            }
            val firstStep = parsedSteps.firstOrNull()
            result.add(
                RouteResult(
                    points = pts,
                    turnCode = firstStep?.turnCode ?: "S",
                    distanceText = formatDistance(firstStep?.distanceMeters ?: totalDist),
                    streetName = firstStep?.streetName.orEmpty(),
                    totalDistanceMeters = totalDist,
                    durationSeconds = totalDur,
                    steps = parsedSteps
                )
            )
        }
        return result
    }

    private fun httpGetText(url: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10000
            readTimeout = 10000
            setRequestProperty("User-Agent", "${OsmTileFetcher.USER_AGENT} (Android; Galaxy Watch Active 2)")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Accept-Language", "vi,en;q=0.8")
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IOException("HTTP $code")
            }
            return text
        } finally {
            conn.disconnect()
        }
    }

    private fun toRouteResult(route: GoogleMapsApi.GoogleRoute): RouteResult {
        val parsedSteps = ArrayList<RouteStep>(route.steps.size + 1)
        route.steps.forEachIndexed { idx, s ->
            val turn = mapGoogleManeuver(s.maneuver)
            val street = extractStreetName(s.instructions)
            val type = if (idx == 0) "depart" else "turn"
            parsedSteps.add(
                RouteStep(
                    turnCode = turn,
                    instruction = formatStepInstruction(turn, type, street, s.distanceMeters),
                    streetName = street,
                    distanceMeters = s.distanceMeters,
                    durationSeconds = s.durationSeconds
                )
            )
        }
        // Google không trả bước "đến nơi" -> thêm bước cuối giống OSRM để logic điều hướng không đổi
        parsedSteps.add(
            RouteStep(
                turnCode = "arrive",
                instruction = formatStepInstruction("arrive", "arrive", "", 0.0),
                streetName = "",
                distanceMeters = 0.0,
                durationSeconds = 0.0
            )
        )

        val first = parsedSteps.first()
        val target = if (parsedSteps.size > 1) parsedSteps[1] else first
        return RouteResult(
            points = route.points,
            turnCode = target.turnCode,
            distanceText = formatDistance(if (route.steps.isNotEmpty()) first.distanceMeters else route.distanceMeters),
            streetName = target.streetName,
            totalDistanceMeters = route.distanceMeters,
            durationSeconds = route.durationSeconds,
            steps = parsedSteps
        )
    }

    /** Ánh xạ navigationInstruction.maneuver của Google Routes API sang mã rẽ của vòng. */
    fun mapGoogleManeuver(maneuver: String): String = when (maneuver) {
        "TURN_LEFT", "TURN_SHARP_LEFT", "RAMP_LEFT", "ROUNDABOUT_LEFT", "ROUNDABOUT_SHARP_LEFT" -> "left"
        "TURN_SLIGHT_LEFT", "FORK_LEFT", "MERGE_LEFT", "ROUNDABOUT_SLIGHT_LEFT" -> "slight_left"
        "TURN_RIGHT", "TURN_SHARP_RIGHT", "RAMP_RIGHT", "ROUNDABOUT_RIGHT", "ROUNDABOUT_SHARP_RIGHT" -> "right"
        "TURN_SLIGHT_RIGHT", "FORK_RIGHT", "MERGE_RIGHT", "ROUNDABOUT_SLIGHT_RIGHT" -> "slight_right"
        "UTURN_LEFT", "UTURN_RIGHT", "ROUNDABOUT_U_TURN" -> "uturn"
        else -> "straight"
    }

    /**
     * Lấy tên đường từ câu chỉ dẫn tiếng Việt của Google, ví dụ
     * "Rẽ phải tại Nhà hàng X vào Pasteur" -> "Pasteur", "Đi về hướng Đông Bắc trên Lê Thánh Tôn về phía Đồng Khởi" -> "Lê Thánh Tôn".
     */
    fun extractStreetName(instructions: String): String {
        val line = instructions.lineSequence().firstOrNull()?.trim().orEmpty()
        if (line.isEmpty()) return ""
        // ".*" tham lam -> lấy lần xuất hiện CUỐI của từ khóa
        val patterns = listOf(
            Regex("""^.*(?:^|\s)vào\s+(.+)$"""),
            Regex("""^.*(?:^|\s)trên\s+(.+?)(?:\s+về (?:phía|hướng)\s+.*)?$"""),
            Regex("""^.*(?:^|\s)(?:theo|về hướng|về phía)\s+(.+)$""")
        )
        for (re in patterns) {
            val m = re.matchEntire(line) ?: continue
            val name = m.groupValues[1].trim().trimEnd('.', ',')
            if (name.isNotEmpty()) return name
        }
        return ""
    }

    fun turnSymbol(turnCode: String): String = when (turnCode) {
        "left", "slight_left" -> "↰"
        "right", "slight_right" -> "↱"
        "uturn" -> "↺"
        "arrive" -> "⚑"
        else -> "↑"
    }

    fun formatDuration(seconds: Double): String {
        val mins = (seconds / 60.0).roundToInt().coerceAtLeast(1)
        return if (mins < 60) {
            "$mins phút"
        } else {
            val h = mins / 60
            val m = mins % 60
            if (m == 0) "$h giờ" else "$h giờ $m phút"
        }
    }

    private fun formatStepInstruction(
        turnCode: String,
        maneuverType: String,
        streetName: String,
        distanceMeters: Double
    ): String {
        val action = when {
            maneuverType == "depart" -> "Xuất phát"
            turnCode == "arrive" -> "Đến điểm đến"
            turnCode == "left" -> "Rẽ trái"
            turnCode == "slight_left" -> "Chếch trái"
            turnCode == "right" -> "Rẽ phải"
            turnCode == "slight_right" -> "Chếch phải"
            turnCode == "uturn" -> "Quay đầu"
            else -> "Đi thẳng"
        }
        val onStreet = if (streetName.isNotEmpty() && turnCode != "arrive") " vào $streetName" else ""
        val distSuffix = if (turnCode != "arrive" && distanceMeters > 0) " (${formatDistance(distanceMeters)})" else ""
        return "$action$onStreet$distSuffix"
    }

    fun mapManeuverToTurnCode(type: String, modifier: String): String {
        if (type == "arrive") return "arrive"
        return when (modifier) {
            "left", "sharp left" -> "left"
            "slight left" -> "slight_left"
            "right", "sharp right" -> "right"
            "slight right" -> "slight_right"
            "uturn" -> "uturn"
            else -> "straight"
        }
    }

    fun formatDistance(meters: Double): String {
        return if (meters < 1000.0) {
            "${meters.roundToInt().coerceAtLeast(1)} m"
        } else {
            String.format(Locale.US, "%.1f km", meters / 1000.0)
        }
    }

    fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6_371_000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
            sin(dLon / 2) * sin(dLon / 2)
        return 2 * r * atan2(sqrt(a), sqrt(1 - a))
    }

    /** Kết quả khớp vị trí hiện tại lên tuyến đã có (không gọi API). */
    data class RouteProgress(
        /** Khoảng cách từ vị trí tới đoạn polyline gần nhất (m), dùng để phát hiện đi lệch tuyến. */
        val offRouteMeters: Double,
        /** Vị trí đã khớp, tính theo mét dọc polyline từ điểm xuất phát; truyền lại lần sau làm [prevAlongMeters]. */
        val alongMeters: Double,
        /** Tuyến với hướng rẽ kế tiếp, khoảng cách tới chỗ rẽ, quãng đường/thời gian còn lại đã cập nhật. */
        val route: RouteResult
    )

    /** Được lùi lại tối đa chừng này (m) so với lần khớp trước mà không bị phạt (sai số GPS). */
    private const val MATCH_BACKTRACK_TOLERANCE_M = 30.0
    /** Nhảy tới trước quá chừng này (m) so với lần khớp trước thì bắt đầu bị phạt nhẹ. */
    private const val MATCH_FORWARD_TOLERANCE_M = 300.0

    /**
     * Chiếu vị trí (lat, lon) lên polyline của [route] (tuyến gốc lấy từ API) để tính tiến độ
     * mà không cần gọi lại Routes API. Trả null nếu tuyến không có polyline.
     *
     * [prevAlongMeters]: vị trí đã khớp lần trước trên cùng tuyến. Khi có, đoạn polyline được chọn
     * phải liên tục với tiến độ cũ: ở vòng xoay hay chỗ quay đầu, chiều đi và chiều về nằm chồng lên
     * nhau, nên nếu chỉ lấy đoạn gần nhất thì có thể nhận nhầm sang chiều kia. Đi lùi bị phạt nặng,
     * nhảy quá xa về phía trước bị phạt nhẹ.
     */
    fun progressAlong(
        route: RouteResult,
        lat: Double,
        lon: Double,
        prevAlongMeters: Double? = null
    ): RouteProgress? {
        val pts = route.points
        if (pts.size < 2) return null
        // Phép chiếu phẳng cục bộ (đủ chính xác cho khoảng cách vài km)
        val mPerDegLat = 111_320.0
        val mPerDegLon = 111_320.0 * cos(Math.toRadians(lat))
        fun x(p: Pair<Double, Double>) = (p.second - lon) * mPerDegLon
        fun y(p: Pair<Double, Double>) = (p.first - lat) * mPerDegLat

        var polyLen = 0.0
        var minDist = Double.MAX_VALUE
        var bestCost = Double.MAX_VALUE
        var bestAlong = 0.0
        for (i in 0 until pts.lastIndex) {
            val ax = x(pts[i]); val ay = y(pts[i])
            val bx = x(pts[i + 1]); val by = y(pts[i + 1])
            val dx = bx - ax; val dy = by - ay
            val segLen = sqrt(dx * dx + dy * dy)
            val t = if (segLen < 1e-6) 0.0 else ((-ax * dx - ay * dy) / (segLen * segLen)).coerceIn(0.0, 1.0)
            val px = ax + t * dx; val py = ay + t * dy
            val d = sqrt(px * px + py * py)
            val along = polyLen + t * segLen
            if (d < minDist) minDist = d
            var cost = d
            if (prevAlongMeters != null) {
                val back = prevAlongMeters - MATCH_BACKTRACK_TOLERANCE_M - along
                if (back > 0) cost += back
                val ahead = along - prevAlongMeters - MATCH_FORWARD_TOLERANCE_M
                if (ahead > 0) cost += ahead * 0.2
            }
            if (cost < bestCost) {
                bestCost = cost
                bestAlong = along
            }
            polyLen += segLen
        }
        if (polyLen <= 0.0) return null
        val bestDist = minDist

        val total = route.totalDistanceMeters.takeIf { it > 0 } ?: polyLen
        val traveled = total * (bestAlong / polyLen)
        val remaining = (total - traveled).coerceAtLeast(0.0)

        var turn = "arrive"
        var distToTurn = remaining
        var street = ""
        if (remaining > 40.0 && route.steps.size >= 2) {
            var acc = 0.0
            for (sIdx in 0 until route.steps.lastIndex) {
                acc += route.steps[sIdx].distanceMeters
                if (acc > traveled + 10.0) {
                    val next = route.steps[sIdx + 1]
                    turn = next.turnCode
                    distToTurn = (acc - traveled).coerceAtLeast(5.0)
                    street = next.streetName
                    break
                }
            }
        }

        val remainingDur = if (route.durationSeconds > 0 && total > 0) route.durationSeconds * remaining / total else 0.0
        return RouteProgress(
            offRouteMeters = bestDist,
            alongMeters = bestAlong,
            route = route.copy(
                turnCode = turn,
                distanceText = formatDistance(distToTurn.coerceAtLeast(1.0)),
                streetName = street,
                totalDistanceMeters = remaining,
                durationSeconds = remainingDur
            )
        )
    }

    fun turnVietnamese(turnCode: String): String {
        val code = turnCode.lowercase(Locale.US)
        return when {
            code == "l" || code.contains("left") -> "Rẽ trái"
            code == "r" || code.contains("right") -> "Rẽ phải"
            code == "u" || code.contains("uturn") -> "Quay đầu"
            code == "a" || code.contains("arrive") -> "Đến đích"
            else -> "Đi thẳng"
        }
    }

    /** Một đoạn đường OSM: giới hạn tốc độ thật (0 = không có biển) + hình dạng để tìm đường gần nhất. */
    private class RoadWay(val maxSpeedKmh: Int, val pts: List<Pair<Double, Double>>)

    /** Cache danh sách đường theo ô ~220m: 1 request Overpass/ô, sau đó tra cục bộ mỗi lần GPS. */
    private val roadCache = java.util.concurrent.ConcurrentHashMap<String, List<RoadWay>>()
    private const val ROAD_CELL_DEG = 0.002
    private const val ROAD_MATCH_MAX_M = 30.0

    private fun roadCellKey(lat: Double, lon: Double): String =
        "${Math.floor(lat / ROAD_CELL_DEG).toLong()},${Math.floor(lon / ROAD_CELL_DEG).toLong()}"

    /**
     * Đọc tag `maxspeed` của OSM: "50", "50 mph", "maxspeed:forward"...
     * Trả 0 nếu không có biển cụ thể (không đoán theo loại đường).
     */
    internal fun parseMaxSpeedKmh(raw: String): Int {
        val m = Regex("""^\s*(\d+)\s*(mph)?""").find(raw) ?: return 0
        val v = m.groupValues[1].toIntOrNull() ?: return 0
        val kmh = if (m.groupValues[2].isNotEmpty()) Math.round(v * 1.609).toInt() else v
        return if (kmh in 5..150) kmh else 0
    }

    /** Khoảng cách (m) từ điểm tới đoạn thẳng a-b, xấp xỉ phẳng (đủ chính xác trong vài chục mét). */
    private fun distToSegmentM(
        lat: Double, lon: Double, a: Pair<Double, Double>, b: Pair<Double, Double>
    ): Double {
        val kx = 111_320.0 * kotlin.math.cos(Math.toRadians(lat))
        val ky = 110_540.0
        val ax = (a.second - lon) * kx; val ay = (a.first - lat) * ky
        val bx = (b.second - lon) * kx; val by = (b.first - lat) * ky
        val dx = bx - ax; val dy = by - ay
        val len2 = dx * dx + dy * dy
        val t = if (len2 == 0.0) 0.0 else (-(ax * dx + ay * dy) / len2).coerceIn(0.0, 1.0)
        val px = ax + t * dx; val py = ay + t * dy
        return kotlin.math.sqrt(px * px + py * py)
    }

    private fun nearestLimit(ways: List<RoadWay>, lat: Double, lon: Double): Int {
        var best: RoadWay? = null
        var bestD = Double.MAX_VALUE
        for (w in ways) {
            for (i in 0 until w.pts.size - 1) {
                val d = distToSegmentM(lat, lon, w.pts[i], w.pts[i + 1])
                if (d < bestD) { bestD = d; best = w }
            }
        }
        return if (best != null && bestD <= ROAD_MATCH_MAX_M) best.maxSpeedKmh else 0
    }

    /** Tra nhanh từ cache (không gọi mạng). null = ô này chưa tải. */
    fun cachedSpeedLimitKmh(lat: Double, lon: Double): Int? =
        roadCache[roadCellKey(lat, lon)]?.let { nearestLimit(it, lat, lon) }

    /**
     * Giới hạn tốc độ THẬT của đoạn đường đang đi (km/h) theo biển `maxspeed` trên OpenStreetMap.
     * Lấy đúng con đường gần vị trí nhất (≤ 30m). 0 = đoạn đường không có biển giới hạn;
     * null = lỗi mạng (giữ giá trị cũ).
     */
    suspend fun fetchSpeedLimitKmh(lat: Double, lon: Double): Int? = withContext(Dispatchers.IO) {
        cachedSpeedLimitKmh(lat, lon)?.let { return@withContext it }
        val key = roadCellKey(lat, lon)
        val cLat = (Math.floor(lat / ROAD_CELL_DEG) + 0.5) * ROAD_CELL_DEG
        val cLon = (Math.floor(lon / ROAD_CELL_DEG) + 0.5) * ROAD_CELL_DEG
        val ways = runCatching {
            val q = String.format(
                Locale.US,
                "[out:json][timeout:8];way(around:200,%.5f,%.5f)[highway]" +
                    "[highway!~\"^(footway|path|cycleway|steps|pedestrian|track|bridleway|corridor|platform)$\"];" +
                    "out tags geom;",
                cLat, cLon
            )
            val url = "https://overpass-api.de/api/interpreter?data=${URLEncoder.encode(q, "UTF-8")}"
            val root = JSONObject(httpGetText(url))
            val elements = root.optJSONArray("elements") ?: return@runCatching emptyList<RoadWay>()
            val out = ArrayList<RoadWay>(elements.length())
            for (i in 0 until elements.length()) {
                val el = elements.getJSONObject(i)
                val tags = el.optJSONObject("tags") ?: continue
                val geom = el.optJSONArray("geometry") ?: continue
                var limit = parseMaxSpeedKmh(tags.optString("maxspeed", ""))
                if (limit == 0) {
                    val fw = parseMaxSpeedKmh(tags.optString("maxspeed:forward", ""))
                    val bw = parseMaxSpeedKmh(tags.optString("maxspeed:backward", ""))
                    limit = listOf(fw, bw).filter { it > 0 }.minOrNull() ?: 0
                }
                val pts = ArrayList<Pair<Double, Double>>(geom.length())
                for (j in 0 until geom.length()) {
                    val g = geom.getJSONObject(j)
                    pts.add(g.optDouble("lat") to g.optDouble("lon"))
                }
                if (pts.size >= 2) out.add(RoadWay(limit, pts))
            }
            out
        }.getOrNull() ?: return@withContext null
        roadCache[key] = ways
        nearestLimit(ways, lat, lon)
    }
}
