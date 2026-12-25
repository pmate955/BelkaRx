package hu.ha8mz.belkarx

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Aircraft and ground stations heard by the HFDL decoder, built from its map events (see
 * HfdlProtocol.h): positions from performance / frequency data and ADS-C reports, identities
 * from logons and ACARS. UI thread only.
 */
class HfdlTraffic {
    class Position(val lat: Double, val lon: Double, val timeMs: Long, val source: String)

    class Aircraft(var key: String) {
        var icao = ""
        var flight = ""
        var reg = ""
        var gsId = -1
        var lastSeenMs = 0L
        var messages = 0
        val track = ArrayList<Position>()

        val label: String get() = flight.ifEmpty { reg.ifEmpty { icao.ifEmpty { key } } }
        val lastPosition: Position? get() = track.lastOrNull()

        /** Course from the previous position to the last one (degrees from north), if known. */
        fun heading(): Float? {
            if (track.size < 2) return null
            val a = track[track.size - 2]
            val b = track[track.size - 1]
            val lat1 = Math.toRadians(a.lat)
            val lat2 = Math.toRadians(b.lat)
            val dLon = Math.toRadians(b.lon - a.lon)
            val y = sin(dLon) * cos(lat2)
            val x = cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(dLon)
            return Math.toDegrees(atan2(y, x)).toFloat()
        }
    }

    class GroundStation(val id: Int, val name: String, val lat: Double, val lon: Double) {
        var heardMs = 0L
        val shortName: String get() = name.substringBefore(',')
    }

    val aircraft = LinkedHashMap<String, Aircraft>()
    val stations = LinkedHashMap<Int, GroundStation>()

    /** Bumped on every change, so the map knows when to redraw. */
    var version = 0
        private set

    val withPosition: Int get() = aircraft.values.count { it.track.isNotEmpty() }

    /** Ground station list from the decoder: id, name, lat, lon per line (tab separated). */
    fun loadStations(text: String) {
        for (line in text.lineSequence()) {
            val f = line.split('\t')
            if (f.size < 4) continue
            val id = f[0].toIntOrNull() ?: continue
            val lat = f[2].toDoubleOrNull() ?: continue
            val lon = f[3].toDoubleOrNull() ?: continue
            stations[id] = GroundStation(id, f[1], lat, lon)
        }
        version++
    }

    fun clear() {
        aircraft.clear()
        for (gs in stations.values) gs.heardMs = 0L
        version++
    }

    /** Applies the decoder's events; returns true if anything changed. */
    fun apply(events: String, nowMs: Long): Boolean {
        var changed = false
        for (line in events.lineSequence()) {
            val f = line.split('\t')
            when (f.getOrNull(0)) {
                "G" -> {
                    val gs = f.getOrNull(1)?.toIntOrNull()?.let { stations[it] } ?: continue
                    gs.heardMs = nowMs
                    changed = true
                }
                "P" -> {
                    if (f.size < 9) continue
                    val lat = f[5].toDoubleOrNull() ?: continue
                    val lon = f[6].toDoubleOrNull() ?: continue
                    val ac = find(f[1], f[2], f[3])
                    update(ac, f[2], f[3], f[4], f[7].toIntOrNull(), nowMs)
                    val last = ac.track.lastOrNull()
                    if (last == null || last.lat != lat || last.lon != lon) {
                        ac.track.add(Position(lat, lon, nowMs, f[8]))
                        if (ac.track.size > MAX_TRACK) ac.track.removeAt(0)
                    }
                    changed = true
                }
                "I" -> {
                    if (f.size < 6) continue
                    val ac = find(f[1], f[2], f[3])
                    update(ac, f[2], f[3], f[4], f[5].toIntOrNull(), nowMs)
                    changed = true
                }
                "L" -> {
                    if (f.size < 3) continue
                    link(f[1], f[2])
                    changed = true
                }
            }
        }
        if (changed) version++
        return changed
    }

    private fun update(ac: Aircraft, icao: String, flight: String, reg: String, gsId: Int?, nowMs: Long) {
        if (icao.isNotEmpty()) ac.icao = icao
        if (flight.isNotEmpty()) ac.flight = flight
        if (reg.isNotEmpty()) ac.reg = reg
        if (gsId != null) ac.gsId = gsId
        ac.lastSeenMs = nowMs
        ac.messages++
    }

    /** By key, then by ICAO address, then by flight number (seen within the last hours). */
    private fun find(key: String, icao: String, flight: String): Aircraft {
        aircraft[key]?.let { return it }
        if (icao.isNotEmpty()) aircraft[icao]?.let { return it }
        if (flight.isNotEmpty()) {
            aircraft.values.firstOrNull { it.flight == flight }?.let { return it }
        }
        return Aircraft(key).also { aircraft[key] = it }
    }

    /** "AC<id>@<gs>" turned out to be [icao]: rename it, or merge it into the known aircraft. */
    private fun link(oldKey: String, icao: String) {
        val old = aircraft.remove(oldKey) ?: return
        val known = aircraft[icao]
        if (known == null) {
            old.key = icao
            old.icao = icao
            aircraft[icao] = old
            return
        }
        known.track.addAll(old.track)
        known.track.sortBy { it.timeMs }
        while (known.track.size > MAX_TRACK) known.track.removeAt(0)
        if (known.flight.isEmpty()) known.flight = old.flight
        if (known.reg.isEmpty()) known.reg = old.reg
        known.messages += old.messages
        known.lastSeenMs = maxOf(known.lastSeenMs, old.lastSeenMs)
    }

    companion object {
        const val MAX_TRACK = 500
    }
}
