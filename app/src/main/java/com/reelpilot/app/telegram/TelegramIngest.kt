package com.reelpilot.app.telegram

import android.content.Context
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.reelpilot.app.data.AppDatabase
import com.reelpilot.app.data.AppSettings
import com.reelpilot.app.data.CaptionApi
import com.reelpilot.app.data.QueueDao
import com.reelpilot.app.data.QueueItem
import com.reelpilot.app.data.SettingsRepo
import com.reelpilot.app.util.AppLog
import com.reelpilot.app.worker.DownloadWorker
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/**
 * Reads Telegram updates and turns them into queue items.
 * Shared by the always-on polling service and the periodic PostWorker
 * (so links sent while the service is dead are still picked up).
 */
object TelegramIngest {

    private val URL_REGEX = Regex(
        "(https?://|www\\.)[\\w\\-@:%.+~#=]{1,256}\\.[a-zA-Z0-9()]{1,6}\\b[\\w\\-@:%+.~#?&/=]*",
        RegexOption.IGNORE_CASE
    )

    private const val MAX_BOT_FILE = 20L * 1024 * 1024

    // The service and the posting worker both poll; this lock guarantees only
    // one fetch/process cycle runs at a time so an update can never be
    // processed twice (the cause of duplicate downloads).
    private val pollMutex = kotlinx.coroutines.sync.Mutex()

    /** Fetch and process any pending Telegram updates. Returns count processed.
     *  Every configured bot is polled IN PARALLEL (each keeps its own update
     *  offset), so a command sent to any bot is answered within ~1 second —
     *  one bot's idle long-poll never delays another bot's replies.
     *  [longPoll]=false does an instant fetch (used by the posting check so it
     *  never blocks on Telegram); it skips when a poll cycle is already running. */
    suspend fun poll(context: Context, longPoll: Boolean = true): Int {
        if (!longPoll) {
            // The always-on service is already polling — nothing to add.
            if (!pollMutex.tryLock()) return 0
            try {
                return pollAll(context, longPoll = false)
            } finally {
                pollMutex.unlock()
            }
        }
        return pollMutex.withLock { pollAll(context, longPoll = true) }
    }

    private suspend fun pollAll(context: Context, longPoll: Boolean): Int =
        kotlinx.coroutines.coroutineScope {
            val settings = SettingsRepo.get(context).current()
            val bots = SettingsRepo.effectiveBots(settings).filter { it.token.isNotBlank() }
            if (bots.isEmpty()) return@coroutineScope 0
            val counts = bots.map { bot ->
                async { pollBot(context, settings, bot, longPoll) }
            }
            counts.sumOf { it.await() }
        }

    private suspend fun pollBot(
        context: Context,
        settings: AppSettings,
        bot: com.reelpilot.app.data.BotConfig,
        longPoll: Boolean
    ): Int {
        var cursor = loadOffset(context, bot.id)
        var processed = 0
        try {
            val client = TelegramClient(bot.token)
            val updates = client.getUpdates(cursor, if (longPoll) 25 else 0)
            for (i in 0 until updates.length()) {
                val update = updates.getJSONObject(i)
                cursor = update.getLong("update_id") + 1
                try {
                    if (handleUpdate(context, client, settings, bot, update)) processed++
                } catch (e: Exception) {
                    AppLog.log("TG", "update handling failed for ${bot.label()}: ${e.message}")
                }
                // Persist after EVERY update so a later failure can never
                // re-process (and re-reply to) an already handled message.
                saveOffset(context, bot.id, cursor)
            }
        } catch (e: Exception) {
            AppLog.log("TG", "poll failed for ${bot.label()}: ${e.message}")
        }
        return processed
    }

    private suspend fun handleUpdate(
        context: Context,
        client: TelegramClient,
        settings: AppSettings,
        bot: com.reelpilot.app.data.BotConfig,
        update: JSONObject
    ): Boolean {
        val msg = update.optJSONObject("message") ?: return false
        val from = msg.optJSONObject("from")?.optLong("id") ?: return false
        val chat = msg.optJSONObject("chat")?.optLong("id") ?: return false
        // Remember the chat per bot so notifications report back into it.
        if (chat > 0) {
            val repo = SettingsRepo.get(context)
            val bots = SettingsRepo.effectiveBots(repo.current())
            if (bots.firstOrNull()?.id == bot.id) repo.setLastChatId(chat)
            else repo.updateBot(bot.copy(lastChatId = chat))
        }

        if (settings.allowAnyone) {
            // Open mode: any Telegram account can send links (default).
            return handleAuthorized(context, client, msg, chat, bot)
        }

        // Restricted mode: whitelist only; the first user auto-claims ownership.
        val allowed = settings.allowedUsers
        if (allowed.isEmpty()) {
            SettingsRepo.get(context).addAllowedUser(from.toString())
            client.sendMessage(chat, "👋 ReelPilot setup complete: you are now the only user who can queue posts.\n\nSend me any video link (YouTube, TikTok, Twitter...) and I'll download it and post it to Instagram as a reel on your schedule.\n\nTip: video files up to 20 MB work too — for bigger ones, send a link.")
            AppLog.log("TG", "Owner auto-set: $from")
            return handleAuthorized(context, client, msg, chat, bot)
        }
        if (from.toString() !in allowed) {
            AppLog.log("TG", "Ignored message from unauthorized user $from")
            return false
        }
        return handleAuthorized(context, client, msg, chat, bot)
    }

    private suspend fun handleAuthorized(
        context: Context,
        client: TelegramClient,
        msg: JSONObject,
        chat: Long,
        bot: com.reelpilot.app.data.BotConfig
    ): Boolean {
        val dao = AppDatabase.get(context).queueDao()

        // Direct video file?
        val videoObj = msg.optJSONObject("video")
            ?: msg.optJSONObject("document")
                ?.takeIf { it.optString("mime_type", "").startsWith("video/") }
        if (videoObj != null) {
            val size = videoObj.optLong("file_size", 0)
            if (size > MAX_BOT_FILE) {
                client.sendMessage(chat, "⚠️ File is larger than 20 MB (Telegram bot limit).\nSend a video *link* instead — links have no size limit.")
                return true
            }
            val fileId = videoObj.optString("file_id")
            val title = videoObj.optString("file_name", "Telegram video").ifBlank { "Telegram video" }
            enqueue(context, client, dao, QueueItem(
                source = "file", url = fileId, title = title,
                caption = msg.optString("caption", ""), chatId = chat, botId = bot.id
            ), bot)
            return true
        }

        // Link in text?
        val text = msg.optString("text", "")
        if (text.isNotBlank()) {
            // Bot commands first (/list, /status, …) — scoped to this bot's queue.
            if (text.trim().startsWith("/")) {
                return TelegramCommands.handle(context, client, chat, text, bot)
            }
            // Queue EVERY link in the message (users paste several at once).
            val urls = URL_REGEX.findAll(text).map { it.value }.toList()
            if (urls.isNotEmpty()) {
                val caption = text.replace(URL_REGEX, "").trim().take(200)
                urls.forEach { url ->
                    enqueue(context, client, dao, QueueItem(
                        source = "link", url = url,
                        title = "Link: ${url.take(80)}",
                        caption = caption,
                        chatId = chat,
                        botId = bot.id
                    ), bot)
                }
                return true
            }
            client.sendMessage(chat, "🤖 ReelPilot here!\nSend a video link or a video file (≤20 MB) and I'll handle the rest.")
            return true
        }
        return false
    }

    /**
     * Public entry for internal producers (the "Add Page Links" harvester).
     * Runs the EXACT same path as a link received from Telegram: dedupe,
     * caption generation, sequential download, queue insertion and the usual
     * bot notifications ("Queued", downloaded, caption generated…).
     */
    suspend fun ingestLink(
        context: Context,
        url: String,
        bot: com.reelpilot.app.data.BotConfig,
        chatId: Long,
        title: String
    ): Boolean {
        if (bot.token.isBlank()) return false
        val dao = AppDatabase.get(context).queueDao()
        enqueue(
            context, TelegramClient(bot.token), dao,
            QueueItem(
                source = "link", url = url, title = title,
                caption = "", chatId = chatId, botId = bot.id
            ),
            bot
        )
        return true
    }

    private suspend fun enqueue(
        context: Context,
        client: TelegramClient,
        dao: QueueDao,
        item: QueueItem,
        bot: com.reelpilot.app.data.BotConfig
    ) {
        val settings = SettingsRepo.get(context).current()
        val bots = SettingsRepo.effectiveBots(settings)
        // Dedupe within THIS bot's queue: the same link sent to two different
        // bots legitimately queues in both (they are separate queues).
        if (dao.activeItems().any { it.url == item.url && SettingsRepo.ownsItem(bot, it, bots) }) {
            client.sendMessage(item.chatId, "ℹ️ Already in the queue: ${item.title}")
            AppLog.log("TG", "Duplicate skipped: ${item.title}")
            return
        }
        // Link videos get an AI caption generated while the download runs —
        // only when some enabled method has a key with credit left.
        val finalItem = if (item.source == "link" && !item.title.startsWith("[FLOW]") &&
            com.reelpilot.app.worker.CaptionGenerator.anyMethodHasCredit(settings)
        ) item.copy(captionStatus = "pending") else item

        val id = dao.insert(finalItem)
        // Sequential download chain: links sent in a burst download one by
        // one instead of running yt-dlp against itself.
        WorkManager.getInstance(context).enqueueUniqueWork(
            "reelpilot_dl",
            androidx.work.ExistingWorkPolicy.APPEND_OR_REPLACE,
            OneTimeWorkRequestBuilder<DownloadWorker>()
                .setInputData(workDataOf("itemId" to id))
                .build()
        )
        // AI caption generation (link videos only, [FLOW] material excluded).
        if (finalItem.captionStatus == "pending") {
            com.reelpilot.app.worker.CaptionWorker.enqueue(context, id)
        }
        val active = dao.activeItems().filter { SettingsRepo.ownsItem(bot, it, bots) }
        val position = active.indexOfFirst { it.id == id } + 1
        var msg = "📥 Queued (#$position): ${item.title}"
        if (bots.size > 1) msg += "\n🤖 ${bot.label()} queue"
        if (position == 1 && dao.postedCount() == 0) {
            msg += "\n\n⚡ It will upload as soon as possible.\n💡 Want it at a specific time? Reply:\n/time 1 HH:MM\n— every later video will follow the interval from that time."
        }
        client.sendMessage(item.chatId, msg)
        AppLog.log("TG", "Queued #$id: ${item.title}")
    }

    private fun saveOffset(context: Context, botId: String, offset: Long) {
        context.getSharedPreferences("tg", Context.MODE_PRIVATE)
            .edit().putLong("offset_$botId", offset).apply()
    }

    private fun loadOffset(context: Context, botId: String): Long {
        val p = context.getSharedPreferences("tg", Context.MODE_PRIVATE)
        // The legacy single-bot offset carries over to the primary bot "b0".
        val fallback = if (botId == "b0") p.getLong("offset", 0) else 0L
        return p.getLong("offset_$botId", fallback)
    }
}
