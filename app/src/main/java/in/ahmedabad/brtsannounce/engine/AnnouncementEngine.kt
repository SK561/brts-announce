package `in`.ahmedabad.brtsannounce.engine

/**
 * Announcement events emitted by [AnnouncementEngine].
 * Each event carries both the exact audio clip slug(s) and a readable phrase for TalkBack / UI.
 */
sealed class AnnouncementEvent {
    abstract val displayText: String
    abstract val priority: Int

    /** "Next Janmarg station, Y" (~200 m before stop Y). */
    data class Approach(
        val stopId: String,
        val stopName: String,
        val audioSlug: String,
        val distanceMeters: Int
    ) : AnnouncementEvent() {
        override val displayText: String = "Next Janmarg station, $stopName"
        override val priority: Int = 2
    }

    /** "Janmarg station, Y" (at stop Y). */
    data class Arrival(
        val stopId: String,
        val stopName: String,
        val audioSlug: String
    ) : AnnouncementEvent() {
        override val displayText: String = "Janmarg station, $stopName"
        override val priority: Int = 3
    }

    /** "Janmarg station, Y. Next Janmarg station, Z" (when the nearest/current stop changes). */
    data class NearestChanged(
        val currentStopId: String,
        val currentStopName: String,
        val currentAudioSlug: String,
        val nextStopId: String,
        val nextStopName: String,
        val nextAudioSlug: String
    ) : AnnouncementEvent() {
        override val displayText: String = "Janmarg station, $currentStopName. Next Janmarg station, $nextStopName"
        override val priority: Int = 1
    }
}

/**
 * Pure-Kotlin state machine converting [RouteMatchSnapshot] updates into non-spammy
 * stop announcements:
 *  - "Agla station Y" about 200 m before the next stop
 *  - "Station Y aa gaya" at the stop (<= 55 m)
 *  - "Abhi Y, agla Z" when the nearest/current stop changes
 */
class AnnouncementEngine(
    private val approachRadiusMeters: Double = DEFAULT_APPROACH_RADIUS_M,
    private val arrivalRadiusMeters: Double = DEFAULT_ARRIVAL_RADIUS_M,
    private val rearmDistanceMeters: Double = DEFAULT_REARM_DISTANCE_M,
    private val duplicateCooldownMs: Long = DEFAULT_DUPLICATE_COOLDOWN_MS
) {
    private var lastRouteId: String? = null
    private var lastCurrentStopId: String? = null
    private var lastArrivedStopId: String? = null
    private var lastApproachedStopId: String? = null
    private var lastArrivalTimestampMs: Long = 0L
    private var lastNearestChangeTimestampMs: Long = 0L

    fun reset() {
        lastRouteId = null
        lastCurrentStopId = null
        lastArrivedStopId = null
        lastApproachedStopId = null
        lastArrivalTimestampMs = 0L
        lastNearestChangeTimestampMs = 0L
    }

    fun evaluate(snapshot: RouteMatchSnapshot): List<AnnouncementEvent> {
        val events = ArrayList<AnnouncementEvent>(2)
        val nowMs = snapshot.fix.timestampMs
        val route = snapshot.activeRoute

        if (route == null || snapshot.currentStop == null) {
            return events
        }

        // If the route changed, reset per-stop arming state while keeping smooth nearest-stop context
        if (lastRouteId != null && lastRouteId != route.routeId) {
            lastApproachedStopId = null
            lastArrivedStopId = null
        }
        lastRouteId = route.routeId

        val current = snapshot.currentStop
        val next = snapshot.nextStop
        val distCurrent = snapshot.distanceToCurrentStopM
        val distNext = snapshot.distanceToNextStopM

        // Re-arm arrival flag once bus has moved sufficiently away from the last arrived stop
        if (lastArrivedStopId != null && lastArrivedStopId != current.stopId && distCurrent != null && distCurrent > rearmDistanceMeters) {
            lastArrivedStopId = null
        }

        // 1) ARRIVAL: "Station Y aa gaya" when at the current stop (<= 55m)
        val arrivedNow = distCurrent != null && distCurrent <= arrivalRadiusMeters && lastArrivedStopId != current.stopId
        if (arrivedNow) {
            lastArrivedStopId = current.stopId
            lastArrivalTimestampMs = nowMs
            lastApproachedStopId = if (lastApproachedStopId == current.stopId) null else lastApproachedStopId
            lastCurrentStopId = current.stopId
            events.add(
                AnnouncementEvent.Arrival(
                    stopId = current.stopId,
                    stopName = current.name,
                    audioSlug = current.audioSlug
                )
            )
            // After arrival, skip immediately emitting "Abhi Y, agla Z" for the same stop
            return events
        }

        // 2) APPROACH: "Agla station Y" about 200 m before the next stop
        if (next != null && distNext != null &&
            distNext <= approachRadiusMeters &&
            distNext > arrivalRadiusMeters &&
            lastApproachedStopId != next.stopId &&
            lastArrivedStopId != next.stopId
        ) {
            lastApproachedStopId = next.stopId
            lastCurrentStopId = current.stopId
            events.add(
                AnnouncementEvent.Approach(
                    stopId = next.stopId,
                    stopName = next.name,
                    audioSlug = next.audioSlug,
                    distanceMeters = distNext.toInt()
                )
            )
            return events
        }

        // 3) NEAREST STOP CHANGED: "Abhi Y, agla Z"
        val stopChanged = lastCurrentStopId != current.stopId
        if (stopChanged) {
            val prevStopId = lastCurrentStopId
            lastCurrentStopId = current.stopId

            val justAnnouncedSameArrival = lastArrivedStopId == current.stopId &&
                (nowMs - lastArrivalTimestampMs) < duplicateCooldownMs
            val cooledDown = (nowMs - lastNearestChangeTimestampMs) >= MIN_NEAREST_CHANGE_INTERVAL_MS

            if (next != null && !justAnnouncedSameArrival && (prevStopId == null || cooledDown)) {
                lastNearestChangeTimestampMs = nowMs
                events.add(
                    AnnouncementEvent.NearestChanged(
                        currentStopId = current.stopId,
                        currentStopName = current.name,
                        currentAudioSlug = current.audioSlug,
                        nextStopId = next.stopId,
                        nextStopName = next.name,
                        nextAudioSlug = next.audioSlug
                    )
                )
            }
        }

        return events
    }

    /**
     * Builds an on-demand announcement for the "Announce current stop" button / notification action.
     */
    fun buildRepeatEvent(snapshot: RouteMatchSnapshot?): AnnouncementEvent? {
        if (snapshot == null) return null
        val cur = snapshot.currentStop
        val nxt = snapshot.nextStop
        return when {
            cur != null && nxt != null -> AnnouncementEvent.NearestChanged(
                currentStopId = cur.stopId,
                currentStopName = cur.name,
                currentAudioSlug = cur.audioSlug,
                nextStopId = nxt.stopId,
                nextStopName = nxt.name,
                nextAudioSlug = nxt.audioSlug
            )
            cur != null -> AnnouncementEvent.Arrival(
                stopId = cur.stopId,
                stopName = cur.name,
                audioSlug = cur.audioSlug
            )
            snapshot.nearestNetworkStop != null -> AnnouncementEvent.Arrival(
                stopId = snapshot.nearestNetworkStop.stopId,
                stopName = snapshot.nearestNetworkStop.name,
                audioSlug = snapshot.nearestNetworkStop.audioSlug
            )
            else -> null
        }
    }

    companion object {
        const val DEFAULT_APPROACH_RADIUS_M = 220.0
        const val DEFAULT_ARRIVAL_RADIUS_M = 55.0
        const val DEFAULT_REARM_DISTANCE_M = 120.0
        const val DEFAULT_DUPLICATE_COOLDOWN_MS = 30_000L
        private const val MIN_NEAREST_CHANGE_INTERVAL_MS = 8_000L
    }
}
