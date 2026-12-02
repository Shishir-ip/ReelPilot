package com.reelpilot.app.worker

import android.content.Context
import com.reelpilot.app.data.PageLinksStore
import com.reelpilot.app.data.PageHistoryEntry
import com.reelpilot.app.data.PoolReel
import com.reelpilot.app.data.SettingsRepo
import com.reelpilot.app.telegram.NotifyOutbox
import com.reelpilot.app.telegram.TelegramIngest
import com.reelpilot.app.util.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Background engine for "Add Page Links".
 *
 * Ticked every minute from the always-on TgPollService (and as a safety net
 * from the periodic posting check). It only PRODUCES queue items through
 * [TelegramIngest.ingestLink] — the existing download, caption and upload
 * systems are untouched. Posting timing stays with the normal upload
 * interval; the interval here controls how often a new reel is QUEUED.
 */
object PageLinksEngine {

    private val mutex = Mutex()
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .build()

    private const val API = "https://api.apify.com/v2"
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36"

    /** One engine cycle. [forceHarvest] = "Fetch links now", [forceQueueOne] = "Test: add 1 to queue". */
    suspend fun tick(context: Context, forceHarvest: Boolean = false, forceQueueOne: Boolean = false) {
        if (!mutex.tryLock()) return
        try {
            val snap = PageLinksStore.load(context)
            val cfg = snap.config
            if (!cfg.enabled || cfg.pages.isEmpty() || cfg.apifyToken.isBlank()) return
            val st = snap.state

            // 1. Day reset — never touches sentIds.
            val today = PageLinksStore.today()
            if (st.day != today) {
                st.day = today
                st.queuedToday = 0
                st.lastQueueMin = -1
                st.perPageToday.clear()
                st.strikes.clear()
                st.attempts.clear()
            }

            // 2. Clean pool: anything already queued forever is dropped.
            snap.pool.removeAll { it.videoId in snap.sentIds }

            // A requested Test stays pending until a reel actually lands in the queue.
            if (forceQueueOne) st.testPending = true
            val wantOne = st.testPending

            // 3. Harvest manager (a Test with an empty pool forces a harvest).
            try {
                harvest(context, snap, forceHarvest || (wantOne && snap.pool.isEmpty()))
                st.offline = false
            } catch (e: java.io.IOException) {
                st.offline = true
                st.lastError = "offline — ${e.message?.take(80)}"
            } catch (e: Exception) {
                st.lastError = e.message?.take(160) ?: "harvest error"
                AppLog.log("PAGES", "harvest error: ${e.message}")
            }

            // 4+5. Schedule check and fair queueing (never burst).
            try {
                scheduleAndQueue(context, snap, forceQueueOne)
            } catch (e: Exception) {
                st.lastError = e.message?.take(160) ?: "queue error"
                AppLog.log("PAGES", "queue error: ${e.message}")
            }

            PageLinksStore.save(context, snap)
        } finally {
            mutex.unlock()
        }
    }

    // ---- Harvest ----------------------------------------------------------

    private suspend fun harvest(context: Context, snap: PageLinksStore.Snapshot, force: Boolean) {
        val cfg = snap.config
        val st = snap.state

        if (st.pendingRunId.isNotBlank()) {
            val run = apiGet("/actor-runs/${st.pendingRunId}", cfg.apifyToken)
            val status = run.optJSONObject("data")?.optString("status", "") ?: ""
            when (status) {
                "SUCCEEDED" -> {
                    val items = apiGetArray("/datasets/${st.pendingDatasetId}/items", cfg.apifyToken)
                    val added = normalize(items, st.pendingPage, cfg.maxDurationSec, snap.sentIds, snap.pool)
                    val page = st.pendingPage
                    if (added == 0) {
                        st.strikes[page] = (st.strikes[page] ?: 0) + 1
                        if ((st.strikes[page] ?: 0) >= 3)
                            AppLog.log("PAGES", "Page skipped for today (3 empty harvests): $page")
                        if (st.testPending && items.length() > 0)
                            st.lastError = "Test: page returned ${items.length()} reel(s) but none new (already queued or too long)"
                    } else {
                        st.strikes[page] = 0
                        notifyHarvest(context, snap, page, added)
                    }
                    st.pendingRunId = ""; st.pendingDatasetId = ""; st.pendingPage = ""
                    st.lastError = ""
                    PageLinksStore.save(context, snap)
                }
                "FAILED", "ABORTED", "TIMED-OUT" -> {
                    st.lastError = "Apify run $status — retrying in 10 min"
                    st.retryAt = System.currentTimeMillis() + 10 * 60_000L
                    st.pendingRunId = ""; st.pendingDatasetId = ""; st.pendingPage = ""
                    PageLinksStore.save(context, snap)
                }
                // RUNNING / READY → keep waiting.
            }
            return
        }

        if (snap.pool.size >= 4 && !force) return
        if (System.currentTimeMillis() < st.retryAt && !force) return

        // Page with the fewest pool items (random tie-break), skipping
        // pages that struck out 3 times today.
        val counts = cfg.pages.associateWith { p -> snap.pool.count { it.pageUrl == p } }
        val eligible = cfg.pages.filter { (st.strikes[it] ?: 0) < 3 }
        if (eligible.isEmpty()) return
        val min = eligible.minOf { counts[it] ?: 0 }
        val page = eligible.filter { (counts[it] ?: 0) == min }.random()
        val depth = 25   // fixed: keeps Apify cost ~25 reels per harvest on the free plan

        val isIg = page.contains("instagram.com", ignoreCase = true)
        val actor = if (isIg) "apify~instagram-reel-scraper" else "apify~facebook-reels-scraper"
        val body = if (isIg) JSONObject()
            .put("username", JSONArray(listOf(page)))
            .put("resultsLimit", depth)
            .put("skipPinnedPosts", true)
        else JSONObject()
            .put("startUrls", JSONArray(listOf(JSONObject().put("url", page))))
            .put("resultsLimit", depth)
            .put("onlyPostsNewerThan", "7 days")

        val resp = apiPost("/acts/$actor/runs", cfg.apifyToken, body)
        val data = resp.optJSONObject("data")
        val runId = data?.optString("id", "") ?: ""
        if (runId.isBlank()) throw IllegalStateException("Apify did not return a run id")
        st.pendingRunId = runId
        st.pendingDatasetId = data.optString("defaultDatasetId", "")
        st.pendingPage = page
        st.lastError = ""
        AppLog.log("PAGES", "Harvest started: $page (depth $depth)")
        PageLinksStore.save(context, snap)
    }

    /** Defensive normalization of FB/IG scraper items into pool reels.
     *  Handles the real apify/facebook-reels-scraper schema (shareable_url,
     *  video.id, playback_video.length_in_second / video.playable_duration_in_ms)
     *  and the instagram-reel-scraper schema (url, shortCode, duration…). */
    private fun normalize(
        items: JSONArray, page: String, maxDur: Int,
        sentIds: Set<String>, pool: MutableList<PoolReel>
    ): Int {
        val existing = pool.map { it.videoId }.toSet()
        var added = 0
        for (i in 0 until items.length()) {
            val o = items.optJSONObject(i) ?: continue
            val isIg = page.contains("instagram.com", ignoreCase = true)
            val video = o.optJSONObject("video")
            val playback = o.optJSONObject("playback_video")

            val url = listOf(
                o.optString("shareable_url"), o.optString("url"), o.optString("topLevelReelUrl"),
                playback?.optString("permalink_url") ?: "", o.optString("videoUrl"), o.optString("postUrl")
            ).firstOrNull { it.isNotBlank() } ?: ""
            var id = listOf(
                video?.optString("id") ?: "", o.optString("shortCode"), o.optString("id"), o.optString("videoId")
            ).firstOrNull { it.isNotBlank() } ?: ""
            if (id.isBlank()) id = Regex("(?:reel|reels|p|tv)/([A-Za-z0-9_-]+)").find(url)?.groupValues?.get(1) ?: ""
            if (id.isBlank()) id = o.optString("post_id")
            if (id.isBlank()) id = Regex("(\\d{6,})").find(url)?.value ?: ""
            var finalUrl = url
            if (finalUrl.isBlank() && id.isNotBlank()) {
                finalUrl = if (isIg) "https://www.instagram.com/reel/$id/" else "https://www.facebook.com/reel/$id"
            }
            if (finalUrl.isBlank() || id.isBlank()) continue

            var dur = listOf(
                playback?.optDouble("length_in_second", 0.0) ?: 0.0,
                o.optDouble("duration", 0.0), o.optDouble("videoDuration", 0.0), o.optDouble("durationSec", 0.0)
            ).firstOrNull { it > 0 } ?: 0.0
            if (dur <= 0) {
                val ms = listOf(
                    video?.optDouble("playable_duration_in_ms", 0.0) ?: 0.0,
                    o.optDouble("playable_duration_in_ms", 0.0), o.optDouble("durationMs", 0.0)
                ).firstOrNull { it > 0 } ?: 0.0
                if (ms > 0) dur = ms / 1000.0
            }
            val durSec = dur.toInt()                      // 0 = unknown → allowed, same as Telegram links
            if (durSec > maxDur) continue                 // known too long → never queue
            if (id in sentIds || id in existing) continue

            val title = listOf(
                o.optString("text"), o.optString("title"), o.optString("caption"),
                o.optJSONObject("message")?.optString("text") ?: ""
            ).firstOrNull { it.isNotBlank() } ?: ""
            pool.add(PoolReel(id, finalUrl, durSec, title.replace('\n', ' ').trim().take(120), page))
            added++
        }
        return added
    }

    private suspend fun notifyHarvest(context: Context, snap: PageLinksStore.Snapshot, page: String, added: Int) {
        val bot = targetBot(context, snap.config.botId) ?: return
        val chat = if (bot.lastChatId != 0L) bot.lastChatId else SettingsRepo.get(context).current().lastChatId
        NotifyOutbox.enqueue(
            context, chat,
            "🌾 Fetched $added new reel(s) from $page\nPool: ${snap.pool.size} waiting",
            bot.id
        )
    }

    // ---- Schedule + fair queueing -----------------------------------------

    private suspend fun scheduleAndQueue(context: Context, snap: PageLinksStore.Snapshot, forceOne: Boolean) {
        val cfg = snap.config
        val st = snap.state
        val nowMin = PageLinksStore.minutesOfDay()
        // Next slot = last actual queueing + interval (start time before the first).
        // Missed slots while the phone was off simply don't exist — no catch-up
        // burst, and skipped slots never count against the daily limit.
        val due = if (st.lastQueueMin >= 0) st.lastQueueMin + cfg.intervalMin else cfg.startMinute

        if (!forceOne) {
            if (nowMin < due) return
            if (st.queuedToday >= cfg.perDay) return
        }
        if (snap.pool.isEmpty()) return                  // harvest refills; slot fires when ready

        // Fair pick: page(s) with the lowest queued-count today, random reel.
        val byPage = snap.pool.groupBy { it.pageUrl }
        val minCount = byPage.keys.minOf { st.perPageToday[it] ?: 0 }
        val candidates = byPage.filter { (st.perPageToday[it.key] ?: 0) == minCount }.values.flatten()
        val reel = candidates.random()

        val bot = targetBot(context, cfg.botId)
        if (bot == null) {
            st.lastError = "No bot configured — add a bot token in Settings"
            return
        }
        val chat = if (bot.lastChatId != 0L) bot.lastChatId else SettingsRepo.get(context).current().lastChatId
        val title = "Page reel: ${reel.title.ifBlank { reel.videoId }}"

        val ok = try {
            TelegramIngest.ingestLink(context, reel.url, bot, chat, title)
        } catch (e: Exception) {
            AppLog.log("PAGES", "queue attempt failed for ${reel.videoId}: ${e.message}")
            false
        }

        if (ok) {
            snap.pool.removeAll { it.videoId == reel.videoId }
            PageLinksStore.markSent(context, snap, reel.videoId)   // permanent — never again
            st.lastQueueMin = nowMin
            if (!forceOne) {
                st.queuedToday++
                st.perPageToday[reel.pageUrl] = (st.perPageToday[reel.pageUrl] ?: 0) + 1
            }
            st.testPending = false
            st.attempts.remove(reel.videoId)
            snap.history.add(PageHistoryEntry(reel.title.ifBlank { reel.videoId }, reel.pageUrl, reel.durationSec, System.currentTimeMillis(), true))
            AppLog.log("PAGES", "Queued reel ${reel.videoId} (${st.queuedToday}/${cfg.perDay} today)")
        } else {
            val tries = (st.attempts[reel.videoId] ?: 0) + 1
            st.attempts[reel.videoId] = tries
            if (tries >= 3) {
                // Broken video must not block the schedule: mark sent anyway.
                snap.pool.removeAll { it.videoId == reel.videoId }
                PageLinksStore.markSent(context, snap, reel.videoId)
                if (!forceOne) {
                    st.queuedToday++
                    st.perPageToday[reel.pageUrl] = (st.perPageToday[reel.pageUrl] ?: 0) + 1
                }
                st.testPending = false
                snap.history.add(PageHistoryEntry(reel.title.ifBlank { reel.videoId }, reel.pageUrl, reel.durationSec, System.currentTimeMillis(), false))
                st.lastError = "Reel ${reel.videoId} failed 3× — skipped permanently"
            }
        }
    }

    private suspend fun targetBot(context: Context, botId: String): com.reelpilot.app.data.BotConfig? {
        val s = SettingsRepo.get(context).current()
        val bots = SettingsRepo.effectiveBots(s)
        return bots.firstOrNull { it.id == botId } ?: bots.firstOrNull()
    }

    // ---- Page URL validation / share-link resolution ----------------------

    /** Validate a pasted line; resolve facebook.com/share/… to the real page.
     *  Returns the resolved URL, or null with [error] set. */
    suspend fun resolvePageUrl(line: String): Pair<String?, String?> = withContext(Dispatchers.IO) {
        var url = line.trim()
        if (url.isBlank()) return@withContext null to "empty line"
        if (!url.startsWith("http")) url = "https://$url"
        val host = try { java.net.URI(url).host?.lowercase() ?: "" } catch (e: Exception) { "" }
        if (!host.endsWith("facebook.com") && !host.endsWith("instagram.com") && !host.endsWith("fb.com")) {
            return@withContext null to "not a Facebook/Instagram link: $line"
        }
        // Short/share links: follow redirects with a browser UA, read canonical.
        if (url.contains("/share/") || host == "fb.com") {
            try {
                val req = Request.Builder().url(url).header("User-Agent", UA).build()
                http.newCall(req).execute().use { resp ->
                    val finalUrl = resp.request.url.toString()
                    val html = resp.body?.string() ?: ""
                    val canonical = Regex("<meta[^>]+property=[\"']og:url[\"'][^>]+content=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
                        .find(html)?.groupValues?.get(1)
                        ?: Regex("<link[^>]+rel=[\"']canonical[\"'][^>]+href=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
                            .find(html)?.groupValues?.get(1)
                    val resolved = canonical ?: finalUrl
                    val rHost = try { java.net.URI(resolved).host?.lowercase() ?: "" } catch (e: Exception) { "" }
                    if ((rHost.endsWith("facebook.com") || rHost.endsWith("instagram.com")) && !resolved.contains("/share/")) {
                        return@withContext resolved to null
                    }
                }
            } catch (e: Exception) { /* fall through */ }
            return@withContext null to "could not resolve short link — paste the full page URL: $line"
        }
        url to null
    }

    // ---- Apify HTTP helpers ------------------------------------------------

    private suspend fun apiGet(path: String, token: String): JSONObject = withContext(Dispatchers.IO) {
        val req = Request.Builder().url("$API$path").header("Authorization", "Bearer $token").build()
        http.newCall(req).execute().use { resp ->
            val body = resp.body?.string() ?: "{}"
            if (!resp.isSuccessful) throw java.io.IOException("Apify HTTP ${resp.code}")
            JSONObject(body)
        }
    }

    private suspend fun apiGetArray(path: String, token: String): JSONArray = withContext(Dispatchers.IO) {
        val req = Request.Builder().url("$API$path").header("Authorization", "Bearer $token").build()
        http.newCall(req).execute().use { resp ->
            val body = resp.body?.string() ?: "[]"
            if (!resp.isSuccessful) throw java.io.IOException("Apify HTTP ${resp.code}")
            JSONArray(body)
        }
    }

    private suspend fun apiPost(path: String, token: String, body: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val req = Request.Builder().url("$API$path")
            .header("Authorization", "Bearer $token")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            val text = resp.body?.string() ?: "{}"
            if (!resp.isSuccessful) throw java.io.IOException("Apify HTTP ${resp.code}: ${text.take(120)}")
            JSONObject(text)
        }
    }
}