package hu.ha8mz.belkarx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HfdlTrafficTest {
    private fun traffic() = HfdlTraffic().apply {
        loadStations("3\tReykjavik, Iceland\t63.847168\t-22.455754\n7\tShannon, Ireland\t52.744089\t-8.926752\n")
    }

    @Test
    fun positionsBuildATrack() {
        val t = traffic()
        t.apply("P\tAC17@7\t\tAC0090\t\t14.0\t-60.0\t7\tPERF\n", 1000L)
        t.apply("P\tAC17@7\t\tAC0090\t\t14.5\t-59.0\t7\tPERF\n", 2000L)
        t.apply("P\tAC17@7\t\tAC0090\t\t14.5\t-59.0\t7\tPERF\n", 3000L)  // same place: no new point
        val ac = t.aircraft["AC17@7"]!!
        assertEquals("AC0090", ac.label)
        assertEquals(2, ac.track.size)
        assertEquals(1, t.withPosition)
        val heading = ac.heading()!!
        assertTrue("north-east, got $heading", heading in 40f..80f)
    }

    @Test
    fun logonLinkRenamesAircraft() {
        val t = traffic()
        t.apply("P\tAC5@3\t\tSU0107\t\t55.8\t33.7\t3\tPERF\n", 1000L)
        t.apply("L\tAC5@3\t4CA123\n", 2000L)
        assertNull(t.aircraft["AC5@3"])
        val ac = t.aircraft["4CA123"]!!
        assertEquals("4CA123", ac.icao)
        assertEquals(1, ac.track.size)
    }

    @Test
    fun linkMergesIntoKnownAircraft() {
        val t = traffic()
        t.apply("I\t4CA123\t4CA123\t\t\t7\n", 1000L)
        t.apply("P\tAC9@7\t\tEI123\tEI-ABC\t53.0\t-10.0\t7\tPERF\n", 2000L)
        t.apply("L\tAC9@7\t4CA123\n", 3000L)
        assertEquals(1, t.aircraft.size)
        val ac = t.aircraft["4CA123"]!!
        assertEquals("EI123", ac.flight)
        assertEquals("EI-ABC", ac.reg)
        assertEquals(1, ac.track.size)
    }

    @Test
    fun groundStationHeardAndClear() {
        val t = traffic()
        t.apply("G\t7\n", 5000L)
        assertEquals(5000L, t.stations[7]!!.heardMs)
        assertEquals("Shannon", t.stations[7]!!.shortName)
        t.apply("I\tAC1@7\t\t\tG-VFOX\t7\n", 6000L)
        assertNotNull(t.aircraft["AC1@7"])
        t.clear()
        assertTrue(t.aircraft.isEmpty())
        assertEquals(0L, t.stations[7]!!.heardMs)
    }

    @Test
    fun malformedLinesAreIgnored() {
        val t = traffic()
        val before = t.version
        assertTrue(!t.apply("P\tshort\n\nX\tunknown\nP\tA\t\t\t\tnot-a-number\t1\t3\tPERF\n", 1L))
        assertEquals(before, t.version)
    }
}
