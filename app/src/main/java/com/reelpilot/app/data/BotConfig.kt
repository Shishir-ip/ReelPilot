package com.reelpilot.app.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * One Telegram bot = one independent queue.
 *
 * Bots are processed in [serial] order: when two bots have videos due at the
 * same time, the lower serial posts first (to all of its selected apps) and
 * the other follows right after — a time clash never breaks anything.
 * Each bot has its own target apps and posting interval; caption generation
 * settings are shared by all bots.
 */
data class BotConfig(
    val id: String,
    val token: String,
    val name: String = "",
    val serial: Int = 1,
    val intervalHours: Int = 2,
    // "interval" = one video every intervalHours; "times" = one video at
    // each of the daily postTimes (repeats every day). Chosen per bot.
    val scheduleMode: String = "interval",
    val postTimes: String = "",   // CSV of daily "HH:mm", e.g. "09:00,21:30"
    val targets: String = "com.instagram.android",
    val nextPostAt: Long = 0L,
    val lastChatId: Long = 0L,
    // Per-bot caption prompt. Blank = use the shared prompt from the Caption
    // tab. Methods and API key pools stay shared by all bots.
    val prompt: String = "",
    // Per-bot watched folder (SAF tree uri). Blank = no folder for this bot
    // (the primary bot falls back to the legacy global watch folder).
    val watchFolderUri: String = ""
) {
    fun label(): String = name.ifBlank { "Bot $serial" }

    fun isTimesMode(): Boolean = scheduleMode == "times" && timesMinutes().isNotEmpty()

    /** Daily posting times as minutes-of-day, sorted and deduplicated. */
    fun timesMinutes(): List<Int> = postTimes.split(',')
        .mapNotNull { t ->
            val p = t.trim().split(":", ".")
            if (p.size == 2) {
                val h = p[0].toIntOrNull()
                val m = p[1].toIntOrNull()
                if (h != null && m != null && h in 0..23 && m in 0..59) h * 60 + m else null
            } else null
        }.distinct().sorted()

    /** Short human description of this bot's schedule. */
    fun scheduleLabel(): String =
        if (isTimesMode()) "daily " + timesMinutes().joinToString(", ") {
            "%02d:%02d".format(it / 60, it % 60)
        }
        else "every ${intervalHours}h"

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("token", token)
        .put("name", name)
        .put("serial", serial)
        .put("interval", intervalHours)
        .put("mode", scheduleMode)
        .put("times", postTimes)
        .put("targets", targets)
        .put("nextAt", nextPostAt)
        .put("chat", lastChatId)
        .put("prompt", prompt)
        .put("watchFolder", watchFolderUri)

    companion object {
        fun fromJson(o: JSONObject): BotConfig = BotConfig(
            id = o.optString("id", ""),
            token = o.optString("token", ""),
            name = o.optString("name", ""),
            serial = o.optInt("serial", 1),
            intervalHours = o.optInt("interval", 2).coerceIn(1, 72),
            scheduleMode = if (o.optString("mode", "interval") == "times") "times" else "interval",
            postTimes = o.optString("times", ""),
            targets = o.optString("targets", "com.instagram.android"),
            nextPostAt = o.optLong("nextAt", 0L),
            lastChatId = o.optLong("chat", 0L),
            prompt = o.optString("prompt", ""),
            watchFolderUri = o.optString("watchFolder", "")
        )

        fun parseList(json: String): List<BotConfig> = try {
            val arr = JSONArray(json)
            (0 until arr.length())
                .map { fromJson(arr.getJSONObject(it)) }
                .filter { it.id.isNotBlank() && it.token.isNotBlank() }
        } catch (e: Exception) {
            emptyList()
        }

        fun toJson(list: List<BotConfig>): String {
            val arr = JSONArray()
            list.forEach { arr.put(it.toJson()) }
            return arr.toString()
        }
    }
}