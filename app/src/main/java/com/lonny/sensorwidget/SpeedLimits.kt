package com.lonny.sensorwidget

import android.content.Context
import android.location.Location
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.floor

enum class LimitSource { OSM, ESTIMATED, MANUAL, NONE }

data class Limit(val kmh: Int?, val source: LimitSource, val road: String?)

private data class Way(
    val id: Long, val name: String?, val highway: String,
    val maxspeed: Int?, val forward: Int?, val backward: Int?,
    /** 1 = one-way along geometry, -1 = against, 0 = two-way */
    val oneway: Int,
    val geom: List<DoubleArray>,
) {
    // Bounding box for a cheap "is this road anywhere near?" test before per-segment math.
    val minLat = geom.minOf { it[0] }; val maxLat = geom.maxOf { it[0] }
    val minLon = geom.minOf { it[1] }; val maxLon = geom.maxOf { it[1] }
}

/**
 * Speed limits from OpenStreetMap via the Overpass API. Roads are downloaded in ~2×2 km tiles
 * (the 3×3 block around the car), cached on disk for 30 days, and each GPS fix is matched to the
 * nearest road segment whose direction agrees with the heading.
 */
class SpeedLimits(ctx: Context, private val scope: CoroutineScope) {
    private val dir = File(ctx.filesDir, "osm").apply { mkdirs() }
    private val tiles = object : LinkedHashMap<String, List<Way>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<Way>>) = size > 60
    }
    @Volatile private var ways: List<Way> = emptyList()
    private var centerTile: String? = null
    @Volatile private var fetching = false
    @Volatile private var tilesChanged = true
    private var failUntil = 0L
    private var current: Way? = null
    @Volatile var lastError: String? = null; private set

    private val endpoints = mutableListOf(
        "https://overpass-api.de/api/interpreter",
        "https://maps.mail.ru/osm/tools/overpass/api/interpreter",
        "https://overpass.kumi.systems/api/interpreter",
    )

    fun lookup(loc: Location): Limit {
        ensureTiles(loc)
        val w = match(loc) ?: return Limit(null, LimitSource.NONE, null)
        val along = if (loc.hasBearing() && loc.speed > 3) directionAlong(w, loc) else true
        val tagged = (if (along) w.forward else w.backward) ?: w.maxspeed
        return if (tagged != null) Limit(tagged, LimitSource.OSM, w.name)
        else Limit(defaultFor(w.highway), LimitSource.ESTIMATED, w.name)
    }

    private fun key(ty: Int, tx: Int) = "${ty}_$tx"

    /** Load the 3×3 tile block around the position from memory/disk; download whatever is missing. */
    private fun ensureTiles(loc: Location) {
        val ty = floor(loc.latitude / TILE).toInt(); val tx = floor(loc.longitude / TILE).toInt()
        val c = key(ty, tx)
        val block = (-1..1).flatMap { dy -> (-1..1).map { dx -> key(ty + dy, tx + dx) } }
        val missing = block.filter { k -> synchronized(tiles) { k !in tiles } && !loadFromDisk(k) }
        if (c != centerTile || tilesChanged) { tilesChanged = false; rebuild(block) }
        centerTile = c
        if (missing.isEmpty() || fetching || System.currentTimeMillis() < failUntil) return
        fetching = true
        scope.launch(Dispatchers.IO) {
            try {
                download(ty, tx)
                lastError = null
                rebuild(block)
            } catch (e: Exception) {
                lastError = e.javaClass.simpleName
                failUntil = System.currentTimeMillis() + 20_000
            } finally { fetching = false }
        }
    }

    private fun rebuild(block: List<String>) {
        val m = LinkedHashMap<Long, Way>()
        synchronized(tiles) { block.forEach { k -> tiles[k]?.forEach { m[it.id] = it } } }
        ways = m.values.toList()
    }

    private fun loadFromDisk(k: String): Boolean {
        val f = File(dir, "$k.json")
        if (!f.exists() || System.currentTimeMillis() - f.lastModified() > 30L * 86_400_000) return false
        return try {
            val arr = JSONArray(f.readText())
            val list = (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i); val g = o.getJSONArray("g")
                Way(o.getLong("id"), o.optString("n").ifBlank { null }, o.getString("h"),
                    o.optInt("m", -1).takeIf { it > 0 }, o.optInt("f", -1).takeIf { it > 0 }, o.optInt("b", -1).takeIf { it > 0 },
                    o.getInt("o"), (0 until g.length() / 2).map { doubleArrayOf(g.getDouble(it * 2), g.getDouble(it * 2 + 1)) })
            }
            synchronized(tiles) { tiles[k] = list }
            tilesChanged = true
            true
        } catch (_: Exception) { false }
    }

    private fun download(ty: Int, tx: Int) {
        val s = (ty - 1) * TILE; val w = (tx - 1) * TILE; val n = (ty + 2) * TILE; val e = (tx + 2) * TILE
        val q = """[out:json][timeout:25];way($s,$w,$n,$e)[highway~"^(motorway|trunk|primary|secondary|tertiary|unclassified|residential|living_street|motorway_link|trunk_link|primary_link|secondary_link|tertiary_link|road)$"];out tags geom;"""
        var last: Exception? = null
        for (ep in endpoints.toList()) {
            try {
                val conn = URL(ep).openConnection() as HttpURLConnection
                conn.requestMethod = "POST"; conn.doOutput = true
                conn.connectTimeout = 8000; conn.readTimeout = 30000
                conn.setRequestProperty("User-Agent", "SensorMonitor-Android/3.0")
                conn.outputStream.use { it.write(("data=" + URLEncoder.encode(q, "UTF-8")).toByteArray()) }
                if (conn.responseCode != 200) throw IllegalStateException("HTTP ${conn.responseCode}")
                val all = parse(conn.inputStream.bufferedReader().readText())
                // Prefer the server that worked next time.
                synchronized(endpoints) { endpoints.remove(ep); endpoints.add(0, ep) }
                store(ty, tx, all)
                return
            } catch (ex: Exception) { last = ex }
        }
        throw last ?: IllegalStateException("no endpoint")
    }

    /** Split the block's roads into their tiles (a road may belong to several) and persist each tile. */
    private fun store(ty: Int, tx: Int, all: List<Way>) {
        for (dy in -1..1) for (dx in -1..1) {
            val y = ty + dy; val x = tx + dx
            val inTile = all.filter { wy -> wy.geom.any { floor(it[0] / TILE).toInt() == y && floor(it[1] / TILE).toInt() == x } }
            val arr = JSONArray()
            inTile.forEach { wy ->
                arr.put(JSONObject().apply {
                    put("id", wy.id); put("n", wy.name ?: ""); put("h", wy.highway); put("o", wy.oneway)
                    wy.maxspeed?.let { put("m", it) }; wy.forward?.let { put("f", it) }; wy.backward?.let { put("b", it) }
                    put("g", JSONArray().apply { wy.geom.forEach { p -> put(p[0]); put(p[1]) } })
                })
            }
            File(dir, "${key(y, x)}.json").writeText(arr.toString())
            synchronized(tiles) { tiles[key(y, x)] = inTile }
            tilesChanged = true
        }
    }

    private fun parse(json: String): List<Way> {
        val out = ArrayList<Way>()
        val els = JSONObject(json).getJSONArray("elements")
        for (i in 0 until els.length()) {
            val e = els.getJSONObject(i)
            if (e.optString("type") != "way") continue
            val tags = e.optJSONObject("tags") ?: continue
            val g = e.optJSONArray("geometry") ?: continue
            val geom = (0 until g.length()).mapNotNull { g.optJSONObject(it)?.let { p -> doubleArrayOf(p.getDouble("lat"), p.getDouble("lon")) } }
            if (geom.size < 2) continue
            val hw = tags.optString("highway")
            val ow = when (tags.optString("oneway")) { "yes", "1", "true" -> 1; "-1", "reverse" -> -1; else -> if (hw == "motorway" || tags.optString("junction") == "roundabout") 1 else 0 }
            out += Way(e.getLong("id"), tags.optString("name").ifBlank { tags.optString("ref").ifBlank { null } }, hw,
                parseSpeed(tags.optString("maxspeed")), parseSpeed(tags.optString("maxspeed:forward")),
                parseSpeed(tags.optString("maxspeed:backward")), ow, geom)
        }
        return out
    }

    private fun match(loc: Location): Way? {
        val maxDist = (loc.accuracy * 1.5).coerceIn(20.0, 45.0)
        val heading = if (loc.hasBearing() && loc.speed > 3) loc.bearing.toDouble() else null
        var best: Way? = null; var bestScore = Double.MAX_VALUE; var curScore = Double.MAX_VALUE
        // ~maxDist in degrees (longitude degrees shrink with latitude).
        val dLat = maxDist / 111_000.0
        val dLon = maxDist / (111_000.0 * kotlin.math.cos(Math.toRadians(loc.latitude)).coerceAtLeast(0.2))
        for (w in ways) {
            if (loc.latitude < w.minLat - dLat || loc.latitude > w.maxLat + dLat ||
                loc.longitude < w.minLon - dLon || loc.longitude > w.maxLon + dLon) {
                if (w.id == current?.id) curScore = Double.MAX_VALUE
                continue
            }
            var wBest = Double.MAX_VALUE
            for (k in 1 until w.geom.size) {
                val a = w.geom[k - 1]; val b = w.geom[k]
                val d = Geo.distanceToSegment(loc.latitude, loc.longitude, a[0], a[1], b[0], b[1])
                if (d > maxDist) continue
                var penalty = 0.0
                if (heading != null) {
                    val sb = Geo.bearing(a[0], a[1], b[0], b[1])
                    val diff = when (w.oneway) {
                        1 -> Geo.angleDiff(heading, sb)
                        -1 -> Geo.angleDiff(heading, sb + 180)
                        else -> minOf(Geo.angleDiff(heading, sb), Geo.angleDiff(heading, sb + 180))
                    }
                    if (diff > 60) continue
                    penalty = diff * 0.4
                }
                wBest = minOf(wBest, d + penalty)
            }
            if (wBest < bestScore) { bestScore = wBest; best = w }
            if (w.id == current?.id) curScore = wBest
        }
        // Hysteresis: stay on the current road unless another is clearly a better match (avoids flicker at junctions).
        if (current != null && curScore < Double.MAX_VALUE && curScore <= bestScore + 6) return current
        current = best
        return best
    }

    private fun directionAlong(w: Way, loc: Location): Boolean {
        var bestD = Double.MAX_VALUE; var sb = 0.0
        for (k in 1 until w.geom.size) {
            val a = w.geom[k - 1]; val b = w.geom[k]
            val d = Geo.distanceToSegment(loc.latitude, loc.longitude, a[0], a[1], b[0], b[1])
            if (d < bestD) { bestD = d; sb = Geo.bearing(a[0], a[1], b[0], b[1]) }
        }
        return Geo.angleDiff(loc.bearing.toDouble(), sb) < 90
    }

    companion object {
        /** Tile size in degrees (~2.2 km of latitude). */
        private const val TILE = 0.02

        fun parseSpeed(raw: String?): Int? {
            if (raw.isNullOrBlank()) return null
            val v = raw.split(";").first().trim().lowercase()
            return when {
                v == "au:urban" || v == "nz:urban" -> 50
                v == "au:rural" || v == "nz:rural" -> 100
                v == "walk" -> 10
                v == "none" || v == "signals" || v == "variable" -> null
                v.endsWith("mph") -> v.filter { it.isDigit() }.toIntOrNull()?.let { (it * 1.609 + 0.5).toInt() }
                else -> v.takeWhile { it.isDigit() }.toIntOrNull()
            }
        }

        /** Typical Australian limits when a road has no maxspeed tag (shown as an estimate). */
        fun defaultFor(highway: String): Int = when (highway) {
            "motorway" -> 110; "trunk" -> 100; "primary" -> 80
            "secondary", "tertiary", "unclassified", "road" -> 60
            "living_street" -> 10
            "residential" -> 50
            else -> if (highway.endsWith("_link")) 60 else 50
        }
    }
}
