package com.abdulrhman.timemachine.storage

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Smart markers + pinned moments (0.1.3).
 *
 * A marker is a point on the timeline that says "something happened
 * here": a notification arrived, the foreground app changed, or a
 * phone call started/ended. A pin is a marker Abdulrhman made himself
 * on a moment he wants to keep — pins never expire and protect their
 * segment from retention, trash, and quotas.
 *
 * Everything is stored locally as JSON in the app-private files dir
 * (markers.json / pins.json). No network, no cloud, no analytics.
 * Notification titles are stored because Abdulrhman asked for them;
 * they never leave the device.
 */
enum class MarkerType {
    NOTIFICATION,
    APP_CHANGE,
    CALL_START,
    CALL_END,
    /** A pin, shown in the markers list as its own filter. */
    PINNED,
}

data class Marker(
    val id: String,
    val timeMillis: Long,
    val type: MarkerType,
    /** Package of the app the marker is about ("" for calls). */
    val appPackage: String,
    val appName: String,
    /** Notification title / app label / "مكالمة واردة" etc. */
    val title: String,
    val detail: String = "",
)

data class Pin(
    val id: String,
    val timeMillis: Long,
    /** File name of the segment this moment lives in. */
    val segmentName: String,
    val note: String,
    val createdMillis: Long,
)

/** Markers are kept while their moment could still be playable:
 * 24h window + 7 days in trash = 8 days, then pruned. */
private const val MARKER_KEEP_MS = 8L * 24 * 60 * 60 * 1000
private const val MAX_MARKERS = 500

object MarkerStore {
    private fun file(context: Context): File =
        File(context.filesDir, "markers.json")

    @Synchronized
    fun add(context: Context, marker: Marker) {
        val all = loadAll(context).toMutableList()
        // Dedupe: same type + app + title within 5 seconds is one event
        // (apps often post the same notification twice).
        val dup = all.any {
            it.type == marker.type && it.appPackage == marker.appPackage &&
                it.title == marker.title &&
                kotlin.math.abs(it.timeMillis - marker.timeMillis) < 5_000
        }
        if (dup) return
        all.add(marker)
        val now = System.currentTimeMillis()
        val kept = all.filter { now - it.timeMillis <= MARKER_KEEP_MS }
            .sortedBy { it.timeMillis }
            .takeLast(MAX_MARKERS)
        save(context, kept)
    }

    @Synchronized
    fun list(context: Context): List<Marker> =
        loadAll(context).sortedByDescending { it.timeMillis }

    @Synchronized
    fun prune(context: Context) {
        val now = System.currentTimeMillis()
        save(context, loadAll(context).filter { now - it.timeMillis <= MARKER_KEEP_MS })
    }

    private fun loadAll(context: Context): List<Marker> {
        val f = file(context)
        if (!f.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(f.readText())
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val type = runCatching { MarkerType.valueOf(o.optString("type")) }
                    .getOrDefault(MarkerType.NOTIFICATION)
                Marker(
                    id = o.optString("id"),
                    timeMillis = o.optLong("timeMillis"),
                    type = type,
                    appPackage = o.optString("appPackage"),
                    appName = o.optString("appName"),
                    title = o.optString("title"),
                    detail = o.optString("detail"),
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun save(context: Context, markers: List<Marker>) {
        val arr = JSONArray()
        for (m in markers) {
            arr.put(
                JSONObject()
                    .put("id", m.id)
                    .put("timeMillis", m.timeMillis)
                    .put("type", m.type.name)
                    .put("appPackage", m.appPackage)
                    .put("appName", m.appName)
                    .put("title", m.title)
                    .put("detail", m.detail),
            )
        }
        runCatching { file(context).writeText(arr.toString()) }
    }
}

object PinStore {
    private fun file(context: Context): File =
        File(context.filesDir, "pins.json")

    @Synchronized
    fun add(context: Context, pin: Pin) {
        val all = loadAll(context).toMutableList()
        // One pin per moment: re-pinning the same moment updates the note.
        all.removeAll { it.timeMillis == pin.timeMillis }
        all.add(pin)
        save(context, all.sortedBy { it.timeMillis })
    }

    @Synchronized
    fun list(context: Context): List<Pin> =
        loadAll(context).sortedByDescending { it.timeMillis }

    @Synchronized
    fun updateNote(context: Context, id: String, note: String) {
        save(context, loadAll(context).map {
            if (it.id == id) it.copy(note = note) else it
        })
    }

    @Synchronized
    fun remove(context: Context, id: String) {
        save(context, loadAll(context).filter { it.id != id })
    }

    /** File names of segments that must never be rotated, trashed, or
     * deleted by quota enforcement while a pin points at them. */
    @Synchronized
    fun pinnedSegmentNames(context: Context): Set<String> =
        loadAll(context).map { it.segmentName }.toSet()

    private fun loadAll(context: Context): List<Pin> {
        val f = file(context)
        if (!f.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(f.readText())
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                Pin(
                    id = o.optString("id"),
                    timeMillis = o.optLong("timeMillis"),
                    segmentName = o.optString("segmentName"),
                    note = o.optString("note"),
                    createdMillis = o.optLong("createdMillis"),
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun save(context: Context, pins: List<Pin>) {
        val arr = JSONArray()
        for (p in pins) {
            arr.put(
                JSONObject()
                    .put("id", p.id)
                    .put("timeMillis", p.timeMillis)
                    .put("segmentName", p.segmentName)
                    .put("note", p.note)
                    .put("createdMillis", p.createdMillis),
            )
        }
        runCatching { file(context).writeText(arr.toString()) }
    }
}
