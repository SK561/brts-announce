package `in`.ahmedabad.brtsannounce.engine

import `in`.ahmedabad.brtsannounce.data.LatLon
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-Kotlin geodetic helpers calibrated for city-scale coordinates (Ahmedabad ~23.0° N).
 */
object GeoMath {
    private const val EARTH_RADIUS_M = 6_371_000.0
    const val METERS_PER_DEG_LAT = 111_320.0

    fun metersPerDegLon(latDeg: Double): Double = METERS_PER_DEG_LAT * cos(Math.toRadians(latDeg))

    fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val rLat1 = Math.toRadians(lat1)
        val rLat2 = Math.toRadians(lat2)
        val sinLat = sin(dLat / 2.0)
        val sinLon = sin(dLon / 2.0)
        val a = sinLat * sinLat + cos(rLat1) * cos(rLat2) * sinLon * sinLon
        val c = 2.0 * atan2(sqrt(a), sqrt((1.0 - a).coerceAtLeast(0.0)))
        return EARTH_RADIUS_M * c
    }

    /**
     * Initial forward bearing from (lat1, lon1) to (lat2, lon2) in degrees [0, 360).
     */
    fun bearingDegrees(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val rLat1 = Math.toRadians(lat1)
        val rLat2 = Math.toRadians(lat2)
        val dLon = Math.toRadians(lon2 - lon1)
        val y = sin(dLon) * cos(rLat2)
        val x = cos(rLat1) * sin(rLat2) - sin(rLat1) * cos(rLat2) * cos(dLon)
        val deg = Math.toDegrees(atan2(y, x))
        return (deg + 360.0) % 360.0
    }

    /**
     * Smallest difference between two bearings in degrees [0, 180].
     */
    fun angleDiffDegrees(a: Double, b: Double): Double {
        var diff = abs(a - b) % 360.0
        if (diff > 180.0) diff = 360.0 - diff
        return diff
    }

    data class SegmentProjection(
        val distanceMeters: Double,
        val fraction: Double,
        val segmentBearingDegrees: Double
    )

    /**
     * Projects point (pLat, pLon) onto segment (aLat, aLon) -> (bLat, bLon)
     * in a local equirectangular tangent plane centered at the point.
     */
    fun projectOntoSegment(
        pLat: Double,
        pLon: Double,
        aLat: Double,
        aLon: Double,
        bLat: Double,
        bLon: Double
    ): SegmentProjection {
        val scaleLon = metersPerDegLon(pLat)
        val ax = (aLon - pLon) * scaleLon
        val ay = (aLat - pLat) * METERS_PER_DEG_LAT
        val bx = (bLon - pLon) * scaleLon
        val by = (bLat - pLat) * METERS_PER_DEG_LAT

        val dx = bx - ax
        val dy = by - ay
        val segLenSq = dx * dx + dy * dy
        val bearing = if (segLenSq < 1e-6) 0.0 else bearingDegrees(aLat, aLon, bLat, bLon)
        if (segLenSq < 1e-6) {
            return SegmentProjection(hypot(ax, ay), 0.0, bearing)
        }
        val t = (-(ax * dx + ay * dy) / segLenSq).coerceIn(0.0, 1.0)
        val projX = ax + t * dx
        val projY = ay + t * dy
        return SegmentProjection(hypot(projX, projY), t, bearing)
    }

    data class PolylineMatch(
        val segmentIndex: Int,
        val distanceMeters: Double,
        val fractionAlongSegment: Double,
        val segmentBearingDegrees: Double
    )

    /**
     * Finds the closest segment on a polyline to (lat, lon).
     */
    fun nearestOnPolyline(lat: Double, lon: Double, polyline: List<LatLon>): PolylineMatch? {
        if (polyline.size < 2) return null
        var best: PolylineMatch? = null
        for (i in 0 until polyline.size - 1) {
            val a = polyline[i]
            val b = polyline[i + 1]
            val proj = projectOntoSegment(lat, lon, a.lat, a.lon, b.lat, b.lon)
            if (best == null || proj.distanceMeters < best.distanceMeters) {
                best = PolylineMatch(
                    segmentIndex = i,
                    distanceMeters = proj.distanceMeters,
                    fractionAlongSegment = proj.fraction,
                    segmentBearingDegrees = proj.segmentBearingDegrees
                )
            }
        }
        return best
    }

    /**
     * Cosine alignment score in [-1, 1] between travel heading and route tangent bearing.
     */
    fun headingAlignment(headingDeg: Double, routeBearingDeg: Double): Double {
        return cos(angleDiffDegrees(headingDeg, routeBearingDeg) * PI / 180.0)
    }
}
