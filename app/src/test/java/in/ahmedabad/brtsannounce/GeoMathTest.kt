package `in`.ahmedabad.brtsannounce

import `in`.ahmedabad.brtsannounce.data.LatLon
import `in`.ahmedabad.brtsannounce.engine.GeoMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GeoMathTest {

    @Test
    fun distanceMeters_zeroForSamePoint() {
        val d = GeoMath.distanceMeters(22.99773, 72.611442, 22.99773, 72.611442)
        assertEquals(0.0, d, 0.001)
    }

    @Test
    fun distanceMeters_oneDegreeLatApprox111km() {
        val d = GeoMath.distanceMeters(23.0, 72.5, 24.0, 72.5)
        assertTrue("Expected ~111.2 km, got $d", d in 111_000.0..111_500.0)
    }

    @Test
    fun bearingDegrees_cardinalDirections() {
        assertEquals(0.0, GeoMath.bearingDegrees(23.0, 72.5, 23.01, 72.5), 0.5)
        assertEquals(90.0, GeoMath.bearingDegrees(23.0, 72.5, 23.0, 72.51), 0.5)
        assertEquals(180.0, GeoMath.bearingDegrees(23.01, 72.5, 23.0, 72.5), 0.5)
        assertEquals(270.0, GeoMath.bearingDegrees(23.0, 72.51, 23.0, 72.5), 0.5)
    }

    @Test
    fun angleDiffDegrees_wrapsAroundNorth() {
        assertEquals(20.0, GeoMath.angleDiffDegrees(350.0, 10.0), 0.001)
        assertEquals(180.0, GeoMath.angleDiffDegrees(0.0, 180.0), 0.001)
    }

    @Test
    fun nearestOnPolyline_projectsMidSegment() {
        val line = listOf(
            LatLon(23.0000, 72.5000),
            LatLon(23.0000, 72.5100)
        )
        // Point slightly north of midpoint
        val match = GeoMath.nearestOnPolyline(23.0005, 72.5050, line)
        assertNotNull(match)
        assertEquals(0, match!!.segmentIndex)
        assertEquals(0.5, match.fractionAlongSegment, 0.02)
        assertTrue("Expected ~55m offset, got ${match.distanceMeters}", match.distanceMeters in 50.0..62.0)
        assertEquals(90.0, match.segmentBearingDegrees, 1.0)
    }
}
