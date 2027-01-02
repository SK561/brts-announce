package `in`.ahmedabad.brtsannounce.engine

import `in`.ahmedabad.brtsannounce.data.BrtsRoute
import `in`.ahmedabad.brtsannounce.data.BrtsStop
import `in`.ahmedabad.brtsannounce.data.GpsFix
import `in`.ahmedabad.brtsannounce.data.LatLon
import `in`.ahmedabad.brtsannounce.data.RouteStop
import `in`.ahmedabad.brtsannounce.data.RouteSummary
import kotlin.math.abs

/**
 * Result of matching the live GPS track against all 109 Ahmedabad BRTS route variants.
 */
data class RouteMatchSnapshot(
    val fix: GpsFix,
    val activeRoute: BrtsRoute?,
    val nearestNetworkStop: BrtsStop?,
    val distanceToNearestNetworkStopM: Double,
    val currentStop: RouteStop?,
    val nextStop: RouteStop?,
    val currentStopIndex: Int,
    val nextStopIndex: Int,
    val distanceToCurrentStopM: Double?,
    val distanceToNextStopM: Double?,
    val headingDegrees: Double?,
    val confidence: Double,
    val isLocked: Boolean
)

/**
 * Infers which BRTS route and direction the phone is travelling on purely from GPS coordinates.
 *
 * Uses:
 *  - Bounding-box prefiltering over all 109 routes
 *  - Point-to-corridor distance averaged over recent fixes
 *  - Heading alignment against segment tangent bearing (separates paired U/D directions)
 *  - Monotonic stop-index progression across the rolling track window
 *  - Hysteresis so overlapping corridors do not cause flip-flopping
 */
class RouteMatcher(
    allStops: List<BrtsStop>,
    private val routeSummaries: List<RouteSummary>,
    private val routeLoader: (String) -> BrtsRoute?
) {
    private val geocodedStops: List<BrtsStop> = allStops.filter { it.hasCoords && it.inRoute }
        .ifEmpty { allStops.filter { it.hasCoords } }

    private val track = ArrayDeque<GpsFix>(MAX_TRACK_SIZE + 2)

    private var lockedRouteId: String? = null
    private var offCorridorStreak: Int = 0
    private var challengerRouteId: String? = null
    private var challengerStreak: Int = 0

    fun reset() {
        track.clear()
        lockedRouteId = null
        offCorridorStreak = 0
        challengerRouteId = null
        challengerStreak = 0
    }

    fun update(fix: GpsFix): RouteMatchSnapshot? {
        // Filter out wildly inaccurate fixes so urban multipath does not trigger false stops
        if (fix.accuracyMeters > MAX_ACCEPTABLE_ACCURACY_M) {
            return null
        }

        // Prune stale fixes and append latest fix
        while (track.isNotEmpty() && fix.timestampMs - track.first().timestampMs > MAX_TRACK_AGE_MS) {
            track.removeFirst()
        }
        track.addLast(fix)
        while (track.size > MAX_TRACK_SIZE) {
            track.removeFirst()
        }

        val (nearestStop, nearestStopDist) = findNearestNetworkStop(fix.lat, fix.lon)
        val heading = inferHeading(fix)

        val candidates = collectCandidateRoutes(fix)
        if (candidates.isEmpty()) {
            handleOffCorridor()
            return RouteMatchSnapshot(
                fix = fix,
                activeRoute = null,
                nearestNetworkStop = nearestStop,
                distanceToNearestNetworkStopM = nearestStopDist,
                currentStop = null,
                nextStop = null,
                currentStopIndex = -1,
                nextStopIndex = -1,
                distanceToCurrentStopM = null,
                distanceToNextStopM = null,
                headingDegrees = heading,
                confidence = 0.0,
                isLocked = false
            )
        }

        val scored = candidates.mapNotNull { scoreCandidate(it, fix, heading) }
            .sortedByDescending { it.score }

        if (scored.isEmpty()) {
            handleOffCorridor()
            return RouteMatchSnapshot(
                fix = fix,
                activeRoute = null,
                nearestNetworkStop = nearestStop,
                distanceToNearestNetworkStopM = nearestStopDist,
                currentStop = null,
                nextStop = null,
                currentStopIndex = -1,
                nextStopIndex = -1,
                distanceToCurrentStopM = null,
                distanceToNextStopM = null,
                headingDegrees = heading,
                confidence = 0.0,
                isLocked = false
            )
        }

        val best = scored.first()
        val lockedCandidate = lockedRouteId?.let { id -> scored.firstOrNull { it.route.routeId == id } }

        val chosen: ScoredRoute = when {
            lockedRouteId == null -> {
                if (best.score >= LOCK_MIN_SCORE && (heading != null || best.corridorDistM <= 65.0)) {
                    // Prefer locking once we have movement direction or very high proximity
                    if (heading != null && best.headingScore > 0.15) {
                        lockedRouteId = best.route.routeId
                    } else if (track.size >= 3 && best.progressionDelta > 0) {
                        lockedRouteId = best.route.routeId
                    }
                }
                challengerRouteId = null
                challengerStreak = 0
                offCorridorStreak = 0
                best
            }

            lockedCandidate == null -> {
                offCorridorStreak++
                if (offCorridorStreak >= OFF_CORRIDOR_UNLOCK_FIXES) {
                    lockedRouteId = best.route.routeId
                    offCorridorStreak = 0
                    challengerRouteId = null
                    challengerStreak = 0
                    best
                } else {
                    // Briefly lost GPS lock on route — fall back to best available
                    best
                }
            }

            best.route.routeId == lockedCandidate.route.routeId -> {
                offCorridorStreak = 0
                challengerRouteId = null
                challengerStreak = 0
                lockedCandidate
            }

            best.score - lockedCandidate.score >= SWITCH_SCORE_MARGIN -> {
                offCorridorStreak = 0
                if (challengerRouteId == best.route.routeId) {
                    challengerStreak++
                } else {
                    challengerRouteId = best.route.routeId
                    challengerStreak = 1
                }
                if (challengerStreak >= SWITCH_CONFIRM_FIXES) {
                    lockedRouteId = best.route.routeId
                    challengerRouteId = null
                    challengerStreak = 0
                    best
                } else {
                    lockedCandidate
                }
            }

            else -> {
                offCorridorStreak = 0
                challengerRouteId = null
                challengerStreak = 0
                lockedCandidate
            }
        }

        val progress = computeStopProgress(chosen.route, fix.lat, fix.lon)
        val currentStop = chosen.route.stops.getOrNull(progress.currentIndex)
        val nextStop = chosen.route.stops.getOrNull(progress.nextIndex)
        val distCurrent = currentStop?.let { GeoMath.distanceMeters(fix.lat, fix.lon, it.lat, it.lon) }
        val distNext = nextStop?.let { GeoMath.distanceMeters(fix.lat, fix.lon, it.lat, it.lon) }
        val normalizedConfidence = (chosen.score / 2.2).coerceIn(0.0, 1.0)
        val isLocked = lockedRouteId == chosen.route.routeId

        return RouteMatchSnapshot(
            fix = fix,
            activeRoute = chosen.route,
            nearestNetworkStop = nearestStop,
            distanceToNearestNetworkStopM = nearestStopDist,
            currentStop = currentStop,
            nextStop = nextStop,
            currentStopIndex = progress.currentIndex,
            nextStopIndex = progress.nextIndex,
            distanceToCurrentStopM = distCurrent,
            distanceToNextStopM = distNext,
            headingDegrees = heading,
            confidence = normalizedConfidence,
            isLocked = isLocked
        )
    }

    private fun handleOffCorridor() {
        offCorridorStreak++
        if (offCorridorStreak >= OFF_CORRIDOR_UNLOCK_FIXES) {
            lockedRouteId = null
            offCorridorStreak = 0
            challengerRouteId = null
            challengerStreak = 0
        }
    }

    private val stopToRoutes: Map<String, List<RouteSummary>> = run {
        val map = HashMap<String, MutableList<RouteSummary>>(geocodedStops.size)
        for (summary in routeSummaries) {
            for (sid in summary.stopIds) {
                map.getOrPut(sid) { ArrayList(4) }.add(summary)
            }
        }
        map
    }

    private fun collectCandidateRoutes(fix: GpsFix): List<BrtsRoute> {
        val marginLat = BBOX_MARGIN_METERS / GeoMath.METERS_PER_DEG_LAT
        val marginLon = BBOX_MARGIN_METERS / GeoMath.metersPerDegLon(fix.lat)

        // Sort stops within 750m by distance ascending so routes serving the closest
        // stops are always evaluated first before hitting MAX_CANDIDATE_ROUTES.
        val nearbyStops = ArrayList<Pair<Double, String>>(32)
        for (stop in geocodedStops) {
            val sLat = stop.lat ?: continue
            val sLon = stop.lon ?: continue
            if (abs(sLat - fix.lat) > STOP_PREFILTER_LAT_DEG ||
                abs(sLon - fix.lon) > STOP_PREFILTER_LON_DEG
            ) {
                continue
            }
            val d = GeoMath.distanceMeters(fix.lat, fix.lon, sLat, sLon)
            if (d <= STOP_PREFILTER_RADIUS_M) {
                nearbyStops.add(d to stop.stopId)
            }
        }
        nearbyStops.sortBy { it.first }

        val candidateSummaries = LinkedHashMap<String, RouteSummary>()
        for ((_, stopId) in nearbyStops) {
            stopToRoutes[stopId]?.forEach { summary ->
                candidateSummaries.putIfAbsent(summary.routeId, summary)
            }
        }

        // Always keep locked route in the candidate set while tracking
        lockedRouteId?.let { locked ->
            if (!candidateSummaries.containsKey(locked)) {
                routeSummaries.firstOrNull { it.routeId == locked }?.let {
                    candidateSummaries[locked] = it
                }
            }
        }

        val source = if (candidateSummaries.isNotEmpty()) {
            candidateSummaries.values
        } else {
            routeSummaries.filter { summary ->
                val bbox = summary.bbox
                bbox == null || bbox.containsExpanded(fix.lat, fix.lon, marginLat, marginLon)
            }
        }

        val result = ArrayList<BrtsRoute>(source.size.coerceAtMost(MAX_CANDIDATE_ROUTES))
        for (summary in source) {
            if (result.size >= MAX_CANDIDATE_ROUTES && summary.routeId != lockedRouteId) {
                continue
            }
            val bbox = summary.bbox
            if (bbox != null && !bbox.containsExpanded(fix.lat, fix.lon, marginLat, marginLon)) {
                continue
            }
            val route = routeLoader(summary.routeId) ?: continue
            if (route.stops.size >= 2) {
                result.add(route)
            }
        }
        return result
    }

    private fun scoreCandidate(route: BrtsRoute, latest: GpsFix, heading: Double?): ScoredRoute? {
        val polyline = routePolyline(route)
        val match = GeoMath.nearestOnPolyline(latest.lat, latest.lon, polyline) ?: return null
        val allowedDist = MAX_CORRIDOR_DISTANCE_M + latest.accuracyMeters.coerceAtMost(40f)
        if (match.distanceMeters > allowedDist) {
            return null
        }

        // Average corridor distance across last up to 5 fixes
        val recentFixes = track.takeLast(5)
        var sumDist = 0.0
        for (f in recentFixes) {
            val m = GeoMath.nearestOnPolyline(f.lat, f.lon, polyline)
            sumDist += m?.distanceMeters ?: allowedDist
        }
        val avgDist = sumDist / recentFixes.size

        val proximityScore = (1.0 - (match.distanceMeters / allowedDist)).coerceIn(0.0, 1.0)
        val trackProximityScore = (1.0 - (avgDist / allowedDist)).coerceIn(0.0, 1.0)

        // Direction alignment: separates paired U/D variants on identical corridors
        val headingScore = if (heading != null) {
            GeoMath.headingAlignment(heading, match.segmentBearingDegrees)
        } else {
            0.0
        }

        // Monotonic stop-index progression across the rolling track window
        val progressionDelta = computeProgressionDelta(route)
        val progressionScore = when {
            progressionDelta > 0 -> 0.55
            progressionDelta < 0 -> -0.65
            else -> 0.0
        }

        val hysteresis = if (route.routeId == lockedRouteId) LOCK_HYSTERESIS_BONUS else 0.0

        val total = (0.55 * proximityScore) +
            (0.45 * trackProximityScore) +
            (0.85 * headingScore) +
            progressionScore +
            hysteresis

        return ScoredRoute(
            route = route,
            score = total,
            corridorDistM = match.distanceMeters,
            headingScore = headingScore,
            progressionDelta = progressionDelta
        )
    }

    private fun computeProgressionDelta(route: BrtsRoute): Int {
        if (track.size < 2) return 0
        val first = track.first()
        val last = track.last()
        val movedM = GeoMath.distanceMeters(first.lat, first.lon, last.lat, last.lon)
        if (movedM < MIN_PROGRESSION_DISPLACEMENT_M) return 0
        val firstIdx = nearestStopIndex(route, first.lat, first.lon)
        val lastIdx = nearestStopIndex(route, last.lat, last.lon)
        return lastIdx - firstIdx
    }

    /**
     * Infers the phone's travel heading purely from coordinates (or FusedLocation bearing at speed).
     */
    private fun inferHeading(latest: GpsFix): Double? {
        // Walk backwards to find a fix at least MIN_HEADING_DISPLACEMENT_M away
        for (i in track.size - 2 downTo 0) {
            val prev = track[i]
            val dist = GeoMath.distanceMeters(prev.lat, prev.lon, latest.lat, latest.lon)
            if (dist >= MIN_HEADING_DISPLACEMENT_M) {
                return GeoMath.bearingDegrees(prev.lat, prev.lon, latest.lat, latest.lon)
            }
        }
        // Fallback to GPS-reported bearing when moving fast enough for reliable course
        val speed = latest.speedMps
        val bearing = latest.bearingDegrees
        if (speed != null && speed >= MIN_BEARING_SPEED_MPS && bearing != null) {
            return ((bearing.toDouble() + 360.0) % 360.0)
        }
        return null
    }

    private fun routePolyline(route: BrtsRoute): List<LatLon> {
        if (route.geometry.size >= 2) return route.geometry
        return route.stops.map { LatLon(it.lat, it.lon) }
    }

    private fun nearestStopIndex(route: BrtsRoute, lat: Double, lon: Double): Int {
        var bestIdx = 0
        var bestDist = Double.MAX_VALUE
        for (i in route.stops.indices) {
            val s = route.stops[i]
            val d = GeoMath.distanceMeters(lat, lon, s.lat, s.lon)
            if (d < bestDist) {
                bestDist = d
                bestIdx = i
            }
        }
        return bestIdx
    }

    private data class StopProgress(val currentIndex: Int, val nextIndex: Int)

    /**
     * Maps the phone onto the ordered stop sequence (current, next).
     * Using stop-to-stop segment projection ensures that while approaching stop Y
     * (~200m out), current=X and next=Y even when Y becomes closer than X.
     */
    private fun computeStopProgress(route: BrtsRoute, lat: Double, lon: Double): StopProgress {
        val stops = route.stops
        if (stops.isEmpty()) return StopProgress(-1, -1)
        if (stops.size == 1) return StopProgress(0, -1)

        var bestSeg = 0
        var bestDist = Double.MAX_VALUE
        var bestT = 0.0
        for (i in 0 until stops.size - 1) {
            val a = stops[i]
            val b = stops[i + 1]
            val proj = GeoMath.projectOntoSegment(lat, lon, a.lat, a.lon, b.lat, b.lon)
            if (proj.distanceMeters < bestDist) {
                bestDist = proj.distanceMeters
                bestSeg = i
                bestT = proj.fraction
            }
        }

        val distToNext = GeoMath.distanceMeters(lat, lon, stops[bestSeg + 1].lat, stops[bestSeg + 1].lon)
        return when {
            distToNext <= ARRIVAL_SNAP_RADIUS_M -> {
                val cur = bestSeg + 1
                val nxt = if (cur + 1 < stops.size) cur + 1 else -1
                StopProgress(cur, nxt)
            }
            bestSeg == stops.size - 2 && bestT >= 0.98 && distToNext <= 80.0 -> {
                StopProgress(stops.size - 1, -1)
            }
            else -> StopProgress(bestSeg, bestSeg + 1)
        }
    }

    private fun findNearestNetworkStop(lat: Double, lon: Double): Pair<BrtsStop?, Double> {
        var best: BrtsStop? = null
        var bestDist = Double.MAX_VALUE
        for (stop in geocodedStops) {
            val sLat = stop.lat ?: continue
            val sLon = stop.lon ?: continue
            val d = GeoMath.distanceMeters(lat, lon, sLat, sLon)
            if (d < bestDist) {
                bestDist = d
                best = stop
            }
        }
        return best to bestDist
    }

    private data class ScoredRoute(
        val route: BrtsRoute,
        val score: Double,
        val corridorDistM: Double,
        val headingScore: Double,
        val progressionDelta: Int
    ) {
        init {
            // Avoid unused warnings in strict checks
            abs(score)
        }
    }

    companion object {
        const val MAX_ACCEPTABLE_ACCURACY_M = 80f
        const val MAX_CORRIDOR_DISTANCE_M = 150.0
        const val BBOX_MARGIN_METERS = 250.0
        const val STOP_PREFILTER_RADIUS_M = 750.0
        const val STOP_PREFILTER_LAT_DEG = 0.008
        const val STOP_PREFILTER_LON_DEG = 0.009
        const val MAX_CANDIDATE_ROUTES = 80
        const val MIN_HEADING_DISPLACEMENT_M = 35.0
        const val MIN_PROGRESSION_DISPLACEMENT_M = 60.0
        const val MIN_BEARING_SPEED_MPS = 1.5f
        const val ARRIVAL_SNAP_RADIUS_M = 55.0
        const val MAX_TRACK_SIZE = 12
        const val MAX_TRACK_AGE_MS = 180_000L
        const val LOCK_MIN_SCORE = 0.65
        const val LOCK_HYSTERESIS_BONUS = 0.35
        const val SWITCH_SCORE_MARGIN = 0.45
        const val SWITCH_CONFIRM_FIXES = 3
        const val OFF_CORRIDOR_UNLOCK_FIXES = 3
    }
}
