package `in`.ahmedabad.brtsannounce.data

data class BrtsStop(
    val stopId: String,
    val agency: String = AGENCY_BRT,
    val name: String,
    val audioSlug: String,
    val lat: Double?,
    val lon: Double?,
    val hasCoords: Boolean,
    val inRoute: Boolean
) {
    companion object {
        const val AGENCY_BRT = "brt"
        const val AGENCY_AMTS = "amts"
    }
}

data class LatLon(
    val lat: Double,
    val lon: Double
)

data class BoundingBox(
    val minLat: Double,
    val maxLat: Double,
    val minLon: Double,
    val maxLon: Double
) {
    fun containsExpanded(lat: Double, lon: Double, marginDegLat: Double, marginDegLon: Double): Boolean {
        return lat >= minLat - marginDegLat &&
            lat <= maxLat + marginDegLat &&
            lon >= minLon - marginDegLon &&
            lon <= maxLon + marginDegLon
    }
}

data class RouteSummary(
    val routeId: String,
    val agency: String = BrtsStop.AGENCY_BRT,
    val assetFile: String,
    val routeCode: String,
    val headsign: String,
    val stopCount: Int,
    val bbox: BoundingBox?,
    val hasGeometry: Boolean,
    val stopIds: List<String>
)

data class RouteStop(
    val sequence: Int,
    val stopId: String,
    val name: String,
    val audioSlug: String,
    val lat: Double,
    val lon: Double,
    val medianMinutesToNext: Double?
)

data class BrtsRoute(
    val routeId: String,
    val agency: String = BrtsStop.AGENCY_BRT,
    val routeCode: String,
    val customerRouteCode: String,
    val headsign: String,
    val variant: String,
    val startStopId: String?,
    val endStopId: String?,
    val bbox: BoundingBox?,
    val stops: List<RouteStop>,
    val geometry: List<LatLon>
)

data class GpsFix(
    val lat: Double,
    val lon: Double,
    val accuracyMeters: Float,
    val speedMps: Float?,
    val bearingDegrees: Float?,
    val timestampMs: Long
)

data class AudioManifest(
    val isPlaceholder: Boolean,
    val voice: String,
    val codec: String,
    val bitrateBps: Int,
    val channels: Int,
    val stationCount: Int
)
