package com.reelpilot.app.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore(name = "reelpilot_settings")

data class AppSettings(
    val botToken: String = "",
    val allowedUsers: Set<String> = emptySet(),
    val allowAnyone: Boolean = true,
    val intervalHours: Int = 2,
    val caption: String = "",
    val autoPost: Boolean = true,
    val nextPostAt: Long = 0L,
    val lastChatId: Long = 0L,
    // Automation timing (seconds) — user-tunable in Settings
    val warmupSec: Int = 4,
    val igOpenWaitSec: Int = 30,
    val nextWaitSec: Int = 75,
    val shareWaitSec: Int = 30,
    val uploadGraceSec: Int = 120,
    // Manual flow (recorded tap steps) — fallback if Instagram redesigns
    val manualFlow: Boolean = false,
    val manualSteps: String = "",        // JSON [[x,y],...] normalized 0..1
    val manualStepDelaySec: Int = 3,
    // Battery / storage / housekeeping
    val batteryAlertPct: Int = 20,       // 0 = alerts off
    val autoDeleteDays: Int = 7,         // keep posted videos N days; 0 = never delete
    val watchFolderUri: String = "",     // SAF tree uri; empty = folder watching off
    // Multi-app posting
    val targets: String = "com.instagram.android",  // CSV of target packages
    val flows: String = "",              // JSON {"pkg": [steps...]} recorded tap flows
    val flowModes: String = "",          // JSON {"pkg":"builtin|manual"} for IG/FB
    // Captions (SocialKit generation + per-app rules)
    val captionApis: String = "",        // JSON [{"name","key","limit","used"}]
    val captionPrompt: String = "",      // blank = built-in default prompt
    val captionResponseField: String = "",  // blank = "banglaCaption"
    val captionModes: String = "",       // JSON {"pkg": "generated|manual|none"}
    val captionManual: String = "",      // JSON {"pkg": "manual text"}
    // CaptAPI + Gemini caption methods
    val captApis: String = "",           // JSON pool of CaptAPI keys (token limits)
    val geminiApis: String = "",         // JSON pool of Gemini API keys (request limits)
    val geminiPrompt: String = "",       // blank = built-in default Gemini prompt
    val scrapGeminiPrompt: String = "",  // blank = built-in default scrap-rewrite prompt
    val captionMethods: String = "",     // JSON {"details":"false",...}; blank = all on
    // Multi-bot: each bot has its own queue, serial, interval and target apps.
    // Blank = legacy single-bot mode (botToken/intervalHours/targets above).
    val bots: String = ""                // JSON array of BotConfig
)

class SettingsRepo(private val context: Context) {

    private object Keys {
        val TOKEN = stringPreferencesKey("bot_token")
        val USERS = stringPreferencesKey("allowed_users")
        val ALLOW_ANYONE = booleanPreferencesKey("allow_anyone")
        val INTERVAL = intPreferencesKey("interval_hours")
        val CAPTION = stringPreferencesKey("caption")
        val AUTO_POST = booleanPreferencesKey("auto_post")
        val NEXT_POST_AT = longPreferencesKey("next_post_at")
        val LAST_CHAT_ID = longPreferencesKey("last_chat_id")
        val WARMUP = intPreferencesKey("warmup_sec")
        val IG_OPEN_WAIT = intPreferencesKey("ig_open_wait_sec")
        val NEXT_WAIT = intPreferencesKey("next_wait_sec")
        val SHARE_WAIT = intPreferencesKey("share_wait_sec")
        val UPLOAD_GRACE = intPreferencesKey("upload_grace_sec")
        val MANUAL_FLOW = booleanPreferencesKey("manual_flow")
        val MANUAL_STEPS = stringPreferencesKey("manual_steps")
        val MANUAL_STEP_DELAY = intPreferencesKey("manual_step_delay_sec")
        val BATTERY_ALERT = intPreferencesKey("battery_alert_pct")
        val AUTO_DELETE_DAYS = intPreferencesKey("auto_delete_days")
        val WATCH_FOLDER = stringPreferencesKey("watch_folder_uri")
        val TARGETS = stringPreferencesKey("targets")
        val FLOWS = stringPreferencesKey("flows")
        val FLOW_MODES = stringPreferencesKey("flow_modes")
        val CAPTION_APIS = stringPreferencesKey("caption_apis")
        val CAPTION_PROMPT = stringPreferencesKey("caption_prompt")
        val CAPTION_RESPONSE_FIELD = stringPreferencesKey("caption_response_field")
        val CAPTION_MODES = stringPreferencesKey("caption_modes")
        val CAPTION_MANUAL = stringPreferencesKey("caption_manual")
        val CAPT_APIS = stringPreferencesKey("capt_apis")
        val GEMINI_APIS = stringPreferencesKey("gemini_apis")
        val GEMINI_PROMPT = stringPreferencesKey("gemini_prompt")
        val SCRAP_GEMINI_PROMPT = stringPreferencesKey("scrap_gemini_prompt")
        val CAPTION_METHODS = stringPreferencesKey("caption_methods")
        val BOTS = stringPreferencesKey("bots")
    }

    val flow: Flow<AppSettings> = context.dataStore.data.map { p ->
        AppSettings(
            botToken = p[Keys.TOKEN] ?: "",
            allowedUsers = (p[Keys.USERS] ?: "").split(",").mapNotNull {
                it.trim().takeIf { s -> s.isNotEmpty() }
            }.toSet(),
            allowAnyone = p[Keys.ALLOW_ANYONE] ?: true,
            intervalHours = p[Keys.INTERVAL] ?: 2,
            caption = p[Keys.CAPTION] ?: "",
            autoPost = p[Keys.AUTO_POST] ?: true,
            nextPostAt = p[Keys.NEXT_POST_AT] ?: 0L,
            lastChatId = p[Keys.LAST_CHAT_ID] ?: 0L,
            warmupSec = p[Keys.WARMUP] ?: 4,
            igOpenWaitSec = p[Keys.IG_OPEN_WAIT] ?: 30,
            nextWaitSec = p[Keys.NEXT_WAIT] ?: 75,
            shareWaitSec = p[Keys.SHARE_WAIT] ?: 30,
            uploadGraceSec = p[Keys.UPLOAD_GRACE] ?: 120,
            manualFlow = p[Keys.MANUAL_FLOW] ?: false,
            manualSteps = p[Keys.MANUAL_STEPS] ?: "",
            manualStepDelaySec = p[Keys.MANUAL_STEP_DELAY] ?: 3,
            batteryAlertPct = p[Keys.BATTERY_ALERT] ?: 20,
            autoDeleteDays = p[Keys.AUTO_DELETE_DAYS] ?: 7,
            watchFolderUri = p[Keys.WATCH_FOLDER] ?: "",
            targets = p[Keys.TARGETS] ?: "com.instagram.android",
            flows = p[Keys.FLOWS] ?: "",
            flowModes = p[Keys.FLOW_MODES] ?: "",
            captionApis = p[Keys.CAPTION_APIS] ?: "",
            captionPrompt = p[Keys.CAPTION_PROMPT] ?: "",
            captionResponseField = p[Keys.CAPTION_RESPONSE_FIELD] ?: "",
            captionModes = p[Keys.CAPTION_MODES] ?: "",
            captionManual = p[Keys.CAPTION_MANUAL] ?: "",
            captApis = p[Keys.CAPT_APIS] ?: "",
            geminiApis = p[Keys.GEMINI_APIS] ?: "",
            geminiPrompt = p[Keys.GEMINI_PROMPT] ?: "",
            scrapGeminiPrompt = p[Keys.SCRAP_GEMINI_PROMPT] ?: "",
            captionMethods = p[Keys.CAPTION_METHODS] ?: "",
            bots = p[Keys.BOTS] ?: ""
        )
    }

    suspend fun current(): AppSettings = flow.first()

    suspend fun setBotToken(v: String) {
        val t = v.trim()
        context.dataStore.edit { it[Keys.TOKEN] = t }
        syncPrimary { it.copy(token = t) }
    }

    // ---- Multi-bot management -------------------------------------------
    // The bots JSON is authoritative once present; the legacy single-bot
    // keys are kept in sync with the PRIMARY (lowest serial) bot so older
    // screens/commands keep working.

    private suspend fun writeBots(list: List<BotConfig>) {
        val normalized = list
            .sortedWith(compareBy({ it.serial }, { it.id }))
            .mapIndexed { i, b -> b.copy(serial = i + 1) }
        context.dataStore.edit { p ->
            p[Keys.BOTS] = BotConfig.toJson(normalized)
            normalized.firstOrNull()?.let { prim ->
                p[Keys.TOKEN] = prim.token
                p[Keys.INTERVAL] = prim.intervalHours
                p[Keys.TARGETS] = prim.targets
                p[Keys.NEXT_POST_AT] = prim.nextPostAt
                p[Keys.LAST_CHAT_ID] = prim.lastChatId
            }
        }
    }

    /** Apply a change to the primary bot when the multi-bot list exists. */
    private suspend fun syncPrimary(change: (BotConfig) -> BotConfig) {
        val s = current()
        if (s.bots.isBlank()) return
        val bots = effectiveBots(s)
        val prim = bots.firstOrNull() ?: return
        writeBots(bots.map { if (it.id == prim.id) change(it) else it })
    }

    suspend fun setBots(list: List<BotConfig>) = writeBots(list)

    suspend fun updateBot(bot: BotConfig) {
        val list = effectiveBots(current()).toMutableList()
        val i = list.indexOfFirst { it.id == bot.id }
        if (i >= 0) list[i] = bot else list.add(bot)
        writeBots(list)
    }

    suspend fun removeBot(id: String) {
        writeBots(effectiveBots(current()).filter { it.id != id })
    }
    suspend fun setAllowAnyone(v: Boolean) = context.dataStore.edit { it[Keys.ALLOW_ANYONE] = v }
    suspend fun setAllowedUsers(v: Set<String>) =
        context.dataStore.edit { it[Keys.USERS] = v.joinToString(",") }
    suspend fun addAllowedUser(id: String) {
        context.dataStore.edit { p ->
            val cur = (p[Keys.USERS] ?: "").split(",").mapNotNull { s -> s.trim().takeIf { it.isNotEmpty() } }
            if (id !in cur) p[Keys.USERS] = (cur + id).joinToString(",")
        }
    }
    suspend fun setIntervalHours(v: Int) {
        val h = v.coerceIn(1, 72)
        context.dataStore.edit { it[Keys.INTERVAL] = h }
        syncPrimary { it.copy(intervalHours = h) }
    }
    suspend fun setCaption(v: String) = context.dataStore.edit { it[Keys.CAPTION] = v }
    suspend fun setAutoPost(v: Boolean) = context.dataStore.edit { it[Keys.AUTO_POST] = v }
    suspend fun setNextPostAt(v: Long) {
        context.dataStore.edit { it[Keys.NEXT_POST_AT] = v }
        syncPrimary { it.copy(nextPostAt = v) }
    }
    suspend fun setLastChatId(v: Long) {
        context.dataStore.edit { it[Keys.LAST_CHAT_ID] = v }
        syncPrimary { it.copy(lastChatId = v) }
    }
    suspend fun setWarmupSec(v: Int) = context.dataStore.edit { it[Keys.WARMUP] = v.coerceIn(1, 20) }
    suspend fun setIgOpenWaitSec(v: Int) = context.dataStore.edit { it[Keys.IG_OPEN_WAIT] = v.coerceIn(10, 90) }
    suspend fun setNextWaitSec(v: Int) = context.dataStore.edit { it[Keys.NEXT_WAIT] = v.coerceIn(30, 180) }
    suspend fun setShareWaitSec(v: Int) = context.dataStore.edit { it[Keys.SHARE_WAIT] = v.coerceIn(10, 120) }
    suspend fun setUploadGraceSec(v: Int) = context.dataStore.edit { it[Keys.UPLOAD_GRACE] = v.coerceIn(30, 600) }

    /** Put every automation timing back to its default. */
    suspend fun resetTiming() = context.dataStore.edit {
        it[Keys.WARMUP] = 4
        it[Keys.IG_OPEN_WAIT] = 30
        it[Keys.NEXT_WAIT] = 75
        it[Keys.SHARE_WAIT] = 30
        it[Keys.UPLOAD_GRACE] = 120
    }

    suspend fun setManualFlow(v: Boolean) = context.dataStore.edit { it[Keys.MANUAL_FLOW] = v }
    suspend fun setManualSteps(json: String) = context.dataStore.edit { it[Keys.MANUAL_STEPS] = json }
    suspend fun setManualStepDelaySec(v: Int) =
        context.dataStore.edit { it[Keys.MANUAL_STEP_DELAY] = v.coerceIn(1, 20) }
    suspend fun setBatteryAlertPct(v: Int) = context.dataStore.edit { it[Keys.BATTERY_ALERT] = v.coerceIn(0, 50) }
    suspend fun setAutoDeleteDays(v: Int) = context.dataStore.edit { it[Keys.AUTO_DELETE_DAYS] = v.coerceIn(0, 30) }
    suspend fun setWatchFolderUri(v: String) = context.dataStore.edit { it[Keys.WATCH_FOLDER] = v }
    suspend fun setTargets(csv: String) {
        context.dataStore.edit { it[Keys.TARGETS] = csv }
        syncPrimary { it.copy(targets = csv) }
    }
    suspend fun setFlows(json: String) = context.dataStore.edit { it[Keys.FLOWS] = json }

    /** Choose built-in automation or the recorded flow for one app (IG/FB). */
    suspend fun setFlowMode(pkg: String, mode: String) {
        val map = parseStringMap(current().flowModes).toMutableMap()
        map[pkg] = mode
        val o = org.json.JSONObject()
        map.forEach { (k, v) -> o.put(k, v) }
        context.dataStore.edit { it[Keys.FLOW_MODES] = o.toString() }
    }
    suspend fun setCaptionApis(json: String) = context.dataStore.edit { it[Keys.CAPTION_APIS] = json }
    suspend fun setCaptionPrompt(v: String) = context.dataStore.edit { it[Keys.CAPTION_PROMPT] = v }
    suspend fun setCaptionResponseField(v: String) = context.dataStore.edit { it[Keys.CAPTION_RESPONSE_FIELD] = v }
    suspend fun setCaptionModes(json: String) = context.dataStore.edit { it[Keys.CAPTION_MODES] = json }
    suspend fun setCaptionManual(json: String) = context.dataStore.edit { it[Keys.CAPTION_MANUAL] = json }
    suspend fun setCaptApis(json: String) = context.dataStore.edit { it[Keys.CAPT_APIS] = json }
    suspend fun setGeminiApis(json: String) = context.dataStore.edit { it[Keys.GEMINI_APIS] = json }
    suspend fun setGeminiPrompt(v: String) = context.dataStore.edit { it[Keys.GEMINI_PROMPT] = v }
    suspend fun setScrapGeminiPrompt(v: String) = context.dataStore.edit { it[Keys.SCRAP_GEMINI_PROMPT] = v }
    suspend fun setCaptionMethods(json: String) = context.dataStore.edit { it[Keys.CAPTION_METHODS] = json }

    /** Save (or overwrite) the recorded flow for one target app. */
    suspend fun setFlow(pkg: String, steps: List<com.reelpilot.app.util.FlowStep>) {
        val map = parseFlows(current().flows).toMutableMap()
        map[pkg] = steps
        setFlows(flowsToJson(map))
    }

    suspend fun clearFlow(pkg: String) {
        val map = parseFlows(current().flows).toMutableMap()
        map.remove(pkg)
        setFlows(flowsToJson(map))
    }

    private fun flowsToJson(map: Map<String, List<com.reelpilot.app.util.FlowStep>>): String {
        val root = org.json.JSONObject()
        map.forEach { (pkg, steps) ->
            val arr = org.json.JSONArray()
            steps.forEach { s ->
                if (s.isText) {
                    arr.put(org.json.JSONObject().apply {
                        put("t", 1); put("x", s.x.toDouble()); put("y", s.y.toDouble())
                    })
                } else {
                    arr.put(org.json.JSONArray(listOf(s.x.toDouble(), s.y.toDouble())))
                }
            }
            root.put(pkg, arr)
        }
        return root.toString()
    }

    companion object {
        const val INSTAGRAM = "com.instagram.android"
        const val FACEBOOK = "com.facebook.katana"

        /** Apps that have a built-in automation (no recorded flow needed). */
        fun hasBuiltIn(pkg: String): Boolean = pkg == INSTAGRAM || pkg == FACEBOOK

        /**
         * Which automation an app uses: "builtin" or "manual" (recorded flow).
         * Only meaningful for apps with a built-in; others always replay taps.
         * Legacy Instagram manual-flow settings map to "manual" when unset.
         */
        fun flowModeFor(s: AppSettings, pkg: String): String {
            val m = parseStringMap(s.flowModes)[pkg]
            if (m == "builtin" || m == "manual") return m
            if (pkg == INSTAGRAM && s.manualFlow && s.manualSteps.isNotBlank()) return "manual"
            return "builtin"
        }

        /** Whether a recorded flow exists for the app (incl. legacy IG keys). */
        fun hasRecordedFlow(s: AppSettings, pkg: String): Boolean =
            parseFlows(s.flows).containsKey(pkg) ||
                (pkg == INSTAGRAM && s.manualFlow && s.manualSteps.isNotBlank())
        val DEFAULT_PROMPT = "Based on the video transcript, write 1 short, catchy bangla caption in natural, conversational Bangla (not robotic or overly formal) that works across Reels, TikTok, and Shorts. Keep it 2–3 lines max with a strong hook, 1–2 emojis and 3 relevant hashtags."

        val DEFAULT_GEMINI_PROMPT = "Generate a catchy, scroll-stopping Bangla caption based on the video summary. Make it emotional, impactful and relatable. Keep it to 1–2 short sentences with exactly 2 relevant emojis and 3 relevant hashtags. Start with a strong hook. Return only the ready-to-post caption."

        val DEFAULT_SCRAP_GEMINI_PROMPT = "Below is the raw scraped caption of a video. Ignore page names, @handles, links, hashtags, credits and filler text. Rewrite it as ONE short, catchy, natural Bangla caption (1–2 sentences, under 200 characters) that captures the video's essence with a strong emotional hook. Do NOT copy the original word-for-word — write it fresh. End with exactly 2 relevant emojis and 3 relevant hashtags. Return only the ready-to-post caption."
        const val GEMINI_MODEL = "gemini-3.5-flash-lite"

        /** Caption methods in fallback order: scrap+Gemini first, verbatim next. */
        val METHOD_ORDER = listOf("scrapgemini", "builtin", "summary", "socialkit")

        /** Enabled methods, in fallback order. Blank setting = all enabled. */
        fun enabledMethods(s: AppSettings): List<String> {
            val map = parseStringMap(s.captionMethods)
            return METHOD_ORDER.filter { map[it] != "false" }
        }

        fun effectiveGeminiPrompt(s: AppSettings): String =
            s.geminiPrompt.ifBlank { DEFAULT_GEMINI_PROMPT }

        fun effectiveScrapGeminiPrompt(s: AppSettings): String =
            s.scrapGeminiPrompt.ifBlank { DEFAULT_SCRAP_GEMINI_PROMPT }

        fun parseCaptionApis(json: String): List<CaptionApi> = CaptionApi.parseList(json)

        fun captionApisToJson(apis: List<CaptionApi>): String = CaptionApi.toJson(apis)

        fun parseTargets(csv: String): List<String> =
            csv.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                .ifEmpty { listOf(INSTAGRAM) }.distinct()

        // ---- Multi-bot helpers ------------------------------------------

        /** All configured bots in serial order. Legacy single-bot setups
         *  surface as one synthetic bot "b0" so nothing breaks on upgrade. */
        fun effectiveBots(s: AppSettings): List<BotConfig> {
            val parsed = BotConfig.parseList(s.bots)
            if (parsed.isNotEmpty()) return parsed.sortedWith(compareBy({ it.serial }, { it.id }))
            if (s.botToken.isBlank()) return emptyList()
            return listOf(
                BotConfig(
                    id = "b0", token = s.botToken, name = "Bot 1", serial = 1,
                    intervalHours = s.intervalHours, targets = s.targets,
                    nextPostAt = s.nextPostAt, lastChatId = s.lastChatId
                )
            )
        }

        fun primaryBot(s: AppSettings): BotConfig? = effectiveBots(s).firstOrNull()

        /** This bot's custom caption prompt, or "" to use the shared one. */
        fun botPromptOverride(s: AppSettings, botId: String): String =
            botFor(s, botId)?.prompt?.trim() ?: ""

        /** The folder this bot watches. The primary bot falls back to the
         *  legacy global watch folder so upgrades keep working. */
        fun watchFolderFor(s: AppSettings, bot: BotConfig): String {
            if (bot.watchFolderUri.isNotBlank()) return bot.watchFolderUri
            if (bot.id == effectiveBots(s).firstOrNull()?.id) return s.watchFolderUri
            return ""
        }

        /** The bot an item belongs to; unknown/legacy ids fall back to primary. */
        fun botFor(s: AppSettings, botId: String): BotConfig? {
            val bots = effectiveBots(s)
            return bots.firstOrNull { it.id == botId } ?: bots.firstOrNull()
        }

        /** Whether [item] is part of [bot]'s queue. Items with a blank or
         *  deleted bot id belong to the primary (lowest serial) bot. */
        fun ownsItem(bot: BotConfig, item: QueueItem, bots: List<BotConfig>): Boolean {
            val primaryId = bots.firstOrNull()?.id
            if (item.botId.isBlank() || bots.none { it.id == item.botId })
                return bot.id == primaryId
            return item.botId == bot.id
        }

        // ---- Flow import / export ---------------------------------------

        /** Portable text form of one app's recorded flow (paste into another app). */
        fun flowToText(steps: List<com.reelpilot.app.util.FlowStep>): String {
            val arr = org.json.JSONArray()
            steps.forEach { s ->
                if (s.isText) {
                    arr.put(org.json.JSONObject().apply {
                        put("t", 1); put("x", s.x.toDouble()); put("y", s.y.toDouble())
                    })
                } else {
                    arr.put(org.json.JSONArray(listOf(s.x.toDouble(), s.y.toDouble())))
                }
            }
            return arr.toString()
        }

        /** Parse exported flow text back into steps. Accepts the raw steps
         *  array or an object with a "steps" array. Null when invalid/empty. */
        fun parseFlowText(text: String): List<com.reelpilot.app.util.FlowStep>? {
            val t = text.trim()
            if (t.isBlank()) return null
            val arrText = if (t.startsWith("[")) t else try {
                org.json.JSONObject(t).optJSONArray("steps")?.toString() ?: return null
            } catch (e: Exception) { return null }
            val steps = parseFlows("{\"f\":$arrText}")["f"] ?: return null
            return steps.ifEmpty { null }
        }

        /** Effective prompt: user's custom one, or the sensible Bangla default. */
        fun effectivePrompt(s: AppSettings): String =
            s.captionPrompt.ifBlank {
                DEFAULT_PROMPT
            }

        fun effectiveResponseField(s: AppSettings): String =
            s.captionResponseField.ifBlank { "banglaCaption" }

        /** Caption mode for one app: "generated" (default), "manual" or "none". */
        fun captionModeFor(s: AppSettings, pkg: String): String =
            parseStringMap(s.captionModes)[pkg] ?: "generated"

        fun manualCaptionFor(s: AppSettings, pkg: String): String =
            parseStringMap(s.captionManual)[pkg] ?: ""

        /** Parse a flat JSON object of strings, e.g. {"pkg":"generated"} */
        fun parseStringMap(json: String): Map<String, String> = try {
            val o = org.json.JSONObject(json)
            val out = mutableMapOf<String, String>()
            val iter = o.keys()
            while (iter.hasNext()) {
                val k = iter.next()
                out[k] = o.optString(k, "")
            }
            out
        } catch (e: Exception) {
            emptyMap()
        }

        // Map of "pkg" -> ordered flow steps. Each step is a legacy (x, y) tap
        // array or a text step object that types the caption when replayed.
        fun parseFlows(json: String): Map<String, List<com.reelpilot.app.util.FlowStep>> = try {
            val o = org.json.JSONObject(json)
            val out = mutableMapOf<String, List<com.reelpilot.app.util.FlowStep>>()
            val keys = o.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val a = o.getJSONArray(k)
                out[k] = (0 until a.length()).map { i ->
                    val el = a.get(i)
                    when (el) {
                        is org.json.JSONObject -> com.reelpilot.app.util.FlowStep(
                            true,
                            el.getDouble("x").toFloat(),
                            el.getDouble("y").toFloat()
                        )
                        else -> {
                            val s = el as org.json.JSONArray
                            com.reelpilot.app.util.FlowStep(false, s.getDouble(0).toFloat(), s.getDouble(1).toFloat())
                        }
                    }
                }
            }
            out
        } catch (e: Exception) {
            emptyMap()
        }

        @Volatile
        private var instance: SettingsRepo? = null

        fun get(context: Context): SettingsRepo =
            instance ?: synchronized(this) {
                instance ?: SettingsRepo(context.applicationContext).also { instance = it }
            }
    }
}
