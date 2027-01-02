package `in`.ahmedabad.brtsannounce.engine

import `in`.ahmedabad.brtsannounce.data.BrtsStop

/**
 * Announcement events emitted by [AnnouncementEngine].
 * Each event carries the agency ("brt" or "amts"), audio clip slug(s),
 * and a readable phrase for TalkBack / UI.
 */
sealed class AnnouncementEvent {
    abstract val agency: String
    abstract val displayText: String
    abstract val priority: Int

    protected fun prefixLabel(): String = if (agency == BrtsStop.AGENCY_AMTS) "AMTS stop" else "Janmarg station"

    /** "Next Janmarg station, Y" / "Next AMTS stop, Y" (~200 m before stop Y). */
    data class Approach(
        val stopId: String,
        val stopName: String,
        val audioSlug: String,
        val distanceMeters: Int,
        override val agency: String = BrtsStop.AGENCY_BRT
    ) : AnnouncementEvent() {
        override val displayText: String = "Next ${prefixLabel()}, $stopName"
        override val priority: Int = 2
    }

    /** "Janmarg station, Y" / "AMTS stop, Y" (at stop Y). */
    data class Arrival(
        val stopId: String,
        val stopName: String,
        val audioSlug: String,
        override val agency: String = BrtsStop.AGENCY_BRT
    ) : AnnouncementEvent() {
        override val displayText: String = "${prefixLabel()}, $stopName"
        override val priority: Int = 3
    }

    /** "Janmarg station, Y. Next Janmarg station, Z" (or AMTS equivalent) on stop change / repeat. */
    data class NearestChanged(
        val currentStopId: String,
        val currentStopName: String,
        val currentAudioSlug: String,
        val nextStopId: String,
        val nextStopName: String,
        val nextAudioSlug: String,
        override val agency: String = BrtsStop.AGENCY_BRT
    ) : AnnouncementEvent() {
        override val displayText: String = "${prefixLabel()}, $currentStopName. Next ${prefixLabel()}, $nextStopName"
        override val priority: Int = 1
    }
}

/**
 * Pure-Kotlin state machine converting [RouteMatchSnapshot] updates into non-spammy
 * stop announcements for both Janmarg BRTS and AMTS municipal buses.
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

        if (lastRouteId != null && lastRouteId != route.routeId) {
            lastApproachedStopId = null
            lastArrivedStopId = null
        }
        lastRouteId = route.routeId

        val agency = route.agency
        val current = snapshot.currentStop
        val next = snapshot.nextStop
        val distCurrent = snapshot.distanceToCurrentStopM
        val distNext = snapshot.distanceToNextStopM

        if (lastArrivedStopId != null && lastArrivedStopId != current.stopId && distCurrent != null && distCurrent > rearmDistanceMeters) {
            lastArrivedStopId = null
        }

        // 1) ARRIVAL: "Janmarg station, X" / "AMTS stop, X" (<= 55m)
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
                    audioSlug = current.audioSlug,
                    agency = agency
                )
            )
            return events
        }

        // 2) APPROACH: "Next Janmarg station, Y" / "Next AMTS stop, Y" (~200 m before next stop)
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
                    distanceMeters = distNext.toInt(),
                    agency = agency
                )
            )
            return events
        }

        // 3) NEAREST STOP CHANGED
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
                        nextAudioSlug = next.audioSlug,
                        agency = agency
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
        val routeAgency = snapshot.activeRoute?.agency ?: BrtsStop.AGENCY_BRT
        return when {
            cur != null && nxt != null -> AnnouncementEvent.NearestChanged(
                currentStopId = cur.stopId,
                currentStopName = cur.name,
                currentAudioSlug = cur.audioSlug,
                nextStopId = nxt.stopId,
                nextStopName = nxt.name,
                nextAudioSlug = nxt.audioSlug,
                agency = routeAgency
            )
            cur != null -> AnnouncementEvent.Arrival(
                stopId = cur.stopId,
                stopName = cur.name,
                audioSlug = cur.audioSlug,
                agency = routeAgency
            )
            snapshot.nearestNetworkStop != null -> AnnouncementEvent.Arrival(
                stopId = snapshot.nearestNetworkStop.stopId,
                stopName = snapshot.nearestNetworkStop.name,
                audioSlug = snapshot.nearestNetworkStop.audioSlug,
                agency = snapshot.nearestNetworkStop.agency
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
