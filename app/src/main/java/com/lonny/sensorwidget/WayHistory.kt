package com.lonny.sensorwidget

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** A finished "find my way back" walk, kept after it ended. */
data class WayRecord(
    val file: File,
    val started: Long,
    val ended: Long,
    val note: String,
    val photo: String?,
    val steps: Int,
    val distance: Double,
    val trail: List<WPt>,
    val back: List<WPt>,
    val marks: List<Mark>,
    val geo: GeoRef?,
)

/**
 * Finished walks: the session file as it was at the end (path out, path back, landmarks, note, photo, GPS reference),
 * one JSON file per walk in files/way/history, newest [KEEP] kept.
 */
object WayHistory {
    private const val KEEP = 30

    fun points(a: JSONArray): List<WPt> = (0 until a.length()).map { i ->
        a.getJSONArray(i).let { p -> WPt(p.getDouble(0), p.getDouble(1), p.getInt(2), p.getLong(3), FloorVia.entries[p.getInt(4)]) }
    }

    /** Move the current session (and its photo) into the history. */
    fun archive(ctx: Context, session: File, photo: File, ended: Long) {
        if (!session.exists()) return
        val o = JSONObject(session.readText())
        val dir = WayService.historyDir(ctx)
        val started = o.optLong("started", ended)
        if (photo.exists() && o.optString("photo").isNotBlank()) {
            val kept = File(dir, "$started.jpg")
            if (photo.renameTo(kept) || runCatching { photo.copyTo(kept, true) }.isSuccess) o.put("photo", kept.path)
        } else o.put("photo", "")
        o.put("ended", ended)
        File(dir, "$started.json").writeText(o.toString())
        files(ctx).drop(KEEP).forEach { delete(it) }
    }

    private fun files(ctx: Context) = WayService.historyDir(ctx).listFiles { f -> f.name.endsWith(".json") }
        .orEmpty().sortedByDescending { it.name.removeSuffix(".json").toLongOrNull() ?: 0L }

    fun list(ctx: Context): List<WayRecord> = files(ctx).mapNotNull { load(it) }

    fun load(f: File): WayRecord? = runCatching {
        val o = JSONObject(f.readText())
        val marks = o.optJSONArray("marks")?.let { m ->
            (0 until m.length()).map { i -> m.getJSONArray(i).let { r -> Mark(r.getInt(0), r.getDouble(1), r.getDouble(2), r.getInt(3), r.getString(4), r.getLong(5)) } }
        }.orEmpty()
        val geo = if (o.has("lat0") && o.optBoolean("absNow", o.optBoolean("abs")))
            GeoRef(o.getDouble("lat0"), o.getDouble("lon0"), o.getDouble("ax0"), o.getDouble("ay0")) else null
        WayRecord(
            f, o.getLong("started"), o.optLong("ended", f.lastModified()), o.optString("note"),
            o.optString("photo").ifBlank { null }?.takeIf { File(it).exists() },
            o.optInt("steps"), o.optDouble("dist", 0.0),
            points(o.getJSONArray("pts")), o.optJSONArray("back")?.let { points(it) }.orEmpty(), marks, geo,
        )
    }.getOrNull()

    fun delete(f: File) {
        File(f.parentFile, f.name.removeSuffix(".json") + ".jpg").delete()
        f.delete()
    }
}
