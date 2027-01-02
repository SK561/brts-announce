package `in`.ahmedabad.brtsannounce.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Loads Ahmedabad Janmarg BRTS stops, route index, and per-route JSON files from assets/.
 * Individual route files (109 JSON files under assets/routes/) are loaded lazily and cached.
 */
class TransitRepository(private val context: Context) {

    private val routeCache = ConcurrentHashMap<String, BrtsRoute>()

    @Volatile
    private var cachedStops: List<BrtsStop>? = null

    @Volatile
    private var cachedSummaries: List<RouteSummary>? = null

    @Volatile
    private var cachedManifest: AudioManifest? = null

    fun getAllStops(): List<BrtsStop> {
        cachedStops?.let { return it }
        synchronized(this) {
            cachedStops?.let { return it }
            val json = readAssetText("stops.json")
            val root = JSONObject(json)
            val arr = root.getJSONArray("stops")
            val list = ArrayList<BrtsStop>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val hasCoords = obj.optBoolean("has_coords", false)
                val lat = if (hasCoords && !obj.isNull("lat")) obj.getDouble("lat") else null
                val lon = if (hasCoords && !obj.isNull("lon")) obj.getDouble("lon") else null
                list.add(
                    BrtsStop(
                        stopId = obj.getString("stop_id"),
                        agency = obj.optString("agency", BrtsStop.AGENCY_BRT),
                        name = obj.getString("name"),
                        audioSlug = obj.getString("audio_slug"),
                        lat = lat,
                        lon = lon,
                        hasCoords = lat != null && lon != null,
                        inRoute = obj.optBoolean("in_route", false)
                    )
                )
            }
            cachedStops = list
            return list
        }
    }

    fun getRouteSummaries(): List<RouteSummary> {
        cachedSummaries?.let { return it }
        synchronized(this) {
            cachedSummaries?.let { return it }
            val json = readAssetText("routes_index.json")
            val root = JSONObject(json)
            val arr = root.getJSONArray("routes")
            val list = ArrayList<RouteSummary>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val bbox = obj.optJSONObject("bbox")?.let { parseBbox(it) }
                val stopIdsArr = obj.optJSONArray("stop_ids") ?: JSONArray()
                val stopIds = ArrayList<String>(stopIdsArr.length())
                for (j in 0 until stopIdsArr.length()) {
                    stopIds.add(stopIdsArr.getString(j))
                }
                list.add(
                    RouteSummary(
                        routeId = obj.getString("route_id"),
                        agency = obj.optString("agency", BrtsStop.AGENCY_BRT),
                        assetFile = obj.getString("file"),
                        routeCode = obj.optString("route_code", obj.getString("route_id")),
                        headsign = obj.optString("headsign", ""),
                        stopCount = obj.optInt("stop_count", stopIds.size),
                        bbox = bbox,
                        hasGeometry = obj.optBoolean("has_geometry", false),
                        stopIds = stopIds
                    )
                )
            }
            cachedSummaries = list
            return list
        }
    }

    fun getRoute(routeId: String): BrtsRoute? {
        routeCache[routeId]?.let { return it }
        val summary = getRouteSummaries().firstOrNull { it.routeId == routeId } ?: return null
        return runCatching {
            val json = readAssetText(summary.assetFile)
            val obj = JSONObject(json)
            val stopsArr = obj.getJSONArray("stops")
            val stops = ArrayList<RouteStop>(stopsArr.length())
            for (i in 0 until stopsArr.length()) {
                val s = stopsArr.getJSONObject(i)
                if (s.isNull("lat") || s.isNull("lon")) continue
                stops.add(
                    RouteStop(
                        sequence = s.getInt("seq"),
                        stopId = s.getString("stop_id"),
                        name = s.getString("name"),
                        audioSlug = s.getString("audio_slug"),
                        lat = s.getDouble("lat"),
                        lon = s.getDouble("lon"),
                        medianMinutesToNext = if (s.isNull("median_minutes_to_next")) {
                            null
                        } else {
                            s.getDouble("median_minutes_to_next")
                        }
                    )
                )
            }
            val geomArr = obj.optJSONArray("geometry") ?: JSONArray()
            val geometry = ArrayList<LatLon>(geomArr.length())
            for (i in 0 until geomArr.length()) {
                val pt = geomArr.getJSONArray(i)
                if (pt.length() >= 2) {
                    geometry.add(LatLon(pt.getDouble(0), pt.getDouble(1)))
                }
            }
            BrtsRoute(
                routeId = obj.getString("route_id"),
                agency = obj.optString("agency", summary.agency),
                routeCode = obj.optString("route_code", obj.getString("route_id")),
                customerRouteCode = obj.optString("customer_route_code", obj.optString("route_code", "")),
                headsign = obj.optString("headsign", ""),
                variant = obj.optString("variant", "NORMAL"),
                startStopId = if (obj.isNull("start_stop_id")) null else obj.optString("start_stop_id"),
                endStopId = if (obj.isNull("end_stop_id")) null else obj.optString("end_stop_id"),
                bbox = obj.optJSONObject("bbox")?.let { parseBbox(it) },
                stops = stops,
                geometry = geometry
            ).also { routeCache[routeId] = it }
        }.getOrNull()
    }

    fun getAudioManifest(): AudioManifest? {
        cachedManifest?.let { return it }
        return runCatching {
            val obj = JSONObject(readAssetText("audio/manifest.json"))
            AudioManifest(
                isPlaceholder = obj.optBoolean("placeholder", false),
                voice = obj.optString("voice", "unknown"),
                codec = obj.optString("codec", "opus"),
                bitrateBps = obj.optInt("bitrate_bps", 24000),
                channels = obj.optInt("channels", 1),
                stationCount = obj.optInt("station_count", 0)
            ).also { cachedManifest = it }
        }.getOrNull()
    }

    private fun parseBbox(obj: JSONObject): BoundingBox {
        return BoundingBox(
            minLat = obj.getDouble("min_lat"),
            maxLat = obj.getDouble("max_lat"),
            minLon = obj.getDouble("min_lon"),
            maxLon = obj.getDouble("max_lon")
        )
    }

    private fun readAssetText(path: String): String {
        return context.assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText() }
    }
}
