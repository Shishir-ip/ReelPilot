package com.reelpilot.app.data

import android.content.Context
import com.reelpilot.app.util.AppLog
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * "Add Page Links" — automatic reel source.
 *
 * Harvests reels from saved Facebook/Instagram pages via Apify and feeds
 * them into the SAME pipeline a Telegram link goes through. This file only
 * stores state; the engine lives in worker/PageLinksEngine.kt.
 *
 * Everything persists as JSON files in filesDir (survives restarts, reboots
 * and app upgrades — no DB migration involved). sentIds lives in its OWN
 * file and is append-only: a video queued by this feature is never queued
 * again, ever.
 */
data class PageLinksConfig(
    val enabled: Boolean = false,
    val pages: List<String> = emptyList(),
    val apifyToken: String = "",
    val startMinute: Int = 9 * 60,      // first fetch of the day, minutes since midnight
    val intervalMin: Int = 60,          // how often a NEW reel is added to the queue
    val perDay: Int = 10,
    val maxDurationSec: Int = 170,
    val botId: String = ""              // which bot's queue receives the reels ("" = primary)
) {
    fun toJson(): JSONObject = JSONObject()
        .put("enabled", enabled)
        .put("pages", JSONArray(pages))
        .put("token", apifyToken)
        .put("start", startMinute)
        .put("interval", intervalMin)
        .put("perDay", perDay)
        .put("maxDur", maxDurationSec)
        .put("bot", botId)

    companion object {
        fun fromJson(o: JSONObject): PageLinksConfig = PageLinksConfig(
            enabled = o.optBoolean("enabled", false),
            pages = o.optJSONArray("pages")?.let { a ->
                (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() }
            } ?: emptyList(),
            apifyToken = o.optString("token", ""),
            startMinute = o.optInt("start", 9 * 60).coerceIn(0, 23 * 60 + 59),
            intervalMin = o.optInt("interval", 60).coerceIn(1, 24 * 60),
            perDay = o.optInt("perDay", 10).coerceIn(1, 200),
            maxDurationSec = o.optInt("maxDur", 170).coerceIn(5, 3600),
            botId = o.optString("bot", "")
        )
    }
}

/** One harvested reel waiting in the pool. */
data class PoolReel(
    val videoId: String,
    val url: String,
    val durationSec: Int,
    val title: String,
    val pageUrl: String
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", videoId).put("url", url).put("dur", durationSec)
        .put("title", title).put("page", pageUrl)

    companion object {
        fun fromJson(o: JSONObject): PoolReel? {
            val id = o.optString("id")
            val url = o.optString("url")
            if (id.isBlank() || url.isBlank()) return null
            return PoolReel(id, url, o.optInt("dur", 0), o.optString("title", ""), o.optString("page", ""))
        }
    }
}

data class PageHistoryEntry(
    val title: String,
    val pageUrl: String,
    val durationSec: Int,
    val time: Long,
    val ok: Boolean
)

/** Mutable engine state (reset daily except sentIds, which never resets). */
class PageLinksState {
    var day: String = ""
    var queuedToday: Int = 0
    val perPageToday: MutableMap<String, Int> = mutableMapOf()
    var pendingRunId: String = ""
    var pendingDatasetId: String = ""
    var pendingPage: String = ""
    var retryAt: Long = 0L
    val depth: MutableMap<String, Int> = mutableMapOf()      // harvest depth per page
    val strikes: MutableMap<String, Int> = mutableMapOf()    // empty-harvest strikes today
    val attempts: MutableMap<String, Int> = mutableMapOf()   // queue attempts per reel id
    var lastQueueMin: Int = -1
    var testPending: Boolean = false
    var lastError: String = ""
    var offline: Boolean = false

    fun toJson(): JSONObject = JSONObject()
        .put("day", day)
        .put("queued", queuedToday)
        .put("perPage", JSONObject(perPageToday.toMap()))
        .put("runId", pendingRunId)
        .put("datasetId", pendingDatasetId)
        .put("runPage", pendingPage)
        .put("retryAt", retryAt)
        .put("depth", JSONObject(depth.toMap()))
        .put("strikes", JSONObject(strikes.toMap()))
        .put("attempts", JSONObject(attempts.toMap()))
        .put("lastQueueMin", lastQueueMin)
        .put("testPending", testPending)
        .put("lastError", lastError)
        .put("offline", offline)

    companion object {
        fun fromJson(o: JSONObject): PageLinksState = PageLinksState().apply {
            day = o.optString("day", "")
            queuedToday = o.optInt("queued", 0)
            o.optJSONObject("perPage")?.let { j -> j.keys().forEach { perPageToday[it] = j.optInt(it, 0) } }
            pendingRunId = o.optString("runId", "")
            pendingDatasetId = o.optString("datasetId", "")
            pendingPage = o.optString("runPage", "")
            retryAt = o.optLong("retryAt", 0L)
            o.optJSONObject("depth")?.let { j -> j.keys().forEach { depth[it] = j.optInt(it, 25) } }
            o.optJSONObject("strikes")?.let { j -> j.keys().forEach { strikes[it] = j.optInt(it, 0) } }
            o.optJSONObject("attempts")?.let { j -> j.keys().forEach { attempts[it] = j.optInt(it, 0) } }
            lastQueueMin = o.optInt("lastQueueMin", -1)
            testPending = o.optBoolean("testPending", false)
            lastError = o.optString("lastError", "")
            offline = o.optBoolean("offline", false)
        }
    }
}

object PageLinksStore {
    private val lock = Any()

    private fun file(ctx: Context) = File(ctx.filesDir, "pagelinks.json")
    private fun sentFile(ctx: Context) = File(ctx.filesDir, "pagelinks_sent.json")

    class Snapshot(
        val config: PageLinksConfig,
        val pool: MutableList<PoolReel>,
        val state: PageLinksState,
        val history: MutableList<PageHistoryEntry>,
        val sentIds: MutableSet<String>
    )

    /** Load everything. Cheap enough to call on each engine tick. */
    fun load(ctx: Context): Snapshot = synchronized(lock) {
        val root = try {
            JSONObject(file(ctx).takeIf { it.exists() }?.readText() ?: "{}")
        } catch (e: Exception) { JSONObject() }
        val config = PageLinksConfig.fromJson(root.optJSONObject("config") ?: JSONObject())
        val pool = mutableListOf<PoolReel>()
        root.optJSONArray("pool")?.let { a ->
            for (i in 0 until a.length()) PoolReel.fromJson(a.getJSONObject(i))?.let { pool.add(it) }
        }
        val state = PageLinksState.fromJson(root.optJSONObject("state") ?: JSONObject())
        val history = mutableListOf<PageHistoryEntry>()
        root.optJSONArray("history")?.let { a ->
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                history.add(
                    PageHistoryEntry(
                        o.optString("title", ""), o.optString("page", ""),
                        o.optInt("dur", 0), o.optLong("time", 0L), o.optBoolean("ok", true)
                    )
                )
            }
        }
        val sent = mutableSetOf<String>()
        try {
            val a = JSONArray(sentFile(ctx).takeIf { it.exists() }?.readText() ?: "[]")
            for (i in 0 until a.length()) sent.add(a.getString(i))
        } catch (e: Exception) { /* keep empty */ }
        Snapshot(config, pool, state, history, sent)
    }

    /** Persist config/pool/state/history. sentIds is written separately. */
    fun save(ctx: Context, snap: Snapshot) = synchronized(lock) {
        val root = JSONObject()
        root.put("config", snap.config.toJson())
        val poolArr = JSONArray()
        snap.pool.forEach { poolArr.put(it.toJson()) }
        root.put("pool", poolArr)
        root.put("state", snap.state.toJson())
        val histArr = JSONArray()
        snap.history.takeLast(100).forEach { h ->
            histArr.put(
                JSONObject().put("title", h.title).put("page", h.pageUrl)
                    .put("dur", h.durationSec).put("time", h.time).put("ok", h.ok)
            )
        }
        root.put("history", histArr)
        writeAtomic(file(ctx), root.toString())
        writeAtomic(sentFile(ctx), JSONArray(snap.sentIds.toList()).toString())
    }

    /** Append-only permanent memory. Never cleared by anything. */
    fun markSent(ctx: Context, snap: Snapshot, videoId: String) = synchronized(lock) {
        if (snap.sentIds.add(videoId)) {
            writeAtomic(sentFile(ctx), JSONArray(snap.sentIds.toList()).toString())
        }
    }

    private fun writeAtomic(f: File, text: String) {
        try {
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(f)) { f.writeText(text); tmp.delete() }
        } catch (e: Exception) {
            AppLog.log("PAGES", "save failed: ${e.message}")
        }
    }

    fun today(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    fun minutesOfDay(): Int {
        val c = java.util.Calendar.getInstance()
        return c.get(java.util.Calendar.HOUR_OF_DAY) * 60 + c.get(java.util.Calendar.MINUTE)
    }

    fun fmtMinute(min: Int): String = "%02d:%02d".format((min / 60) % 24, min % 60)
}