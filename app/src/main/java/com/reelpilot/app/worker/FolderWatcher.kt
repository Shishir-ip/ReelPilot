package com.reelpilot.app.worker

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.reelpilot.app.data.AppDatabase
import com.reelpilot.app.data.QueueItem
import com.reelpilot.app.data.SettingsRepo
import com.reelpilot.app.data.Status
import com.reelpilot.app.telegram.TelegramClient
import com.reelpilot.app.util.AppLog
import com.reelpilot.app.util.Format
import android.media.MediaMetadataRetriever

/**
 * Watches the user-picked storage folders: any new video file dropped in
 * (e.g. copied over USB from a PC) is auto-queued. Each bot can watch its
 * OWN folder — videos land in that bot's queue. Files are remembered by
 * name+size per folder so the same video is never queued twice.
 */
object FolderWatcher {

    private val VIDEO_EXT = listOf(".mp4", ".mkv", ".webm", ".mov", ".avi", ".m4v")

    suspend fun scan(context: Context) {
        val ctx = context.applicationContext
        val settings = SettingsRepo.get(ctx).current()
        val bots = SettingsRepo.effectiveBots(settings)
        if (bots.isEmpty()) {
            // Legacy single-bot mode: one global folder, primary queue.
            if (settings.watchFolderUri.isNotBlank()) {
                scanFolder(ctx, settings.watchFolderUri, null, settings, "seen")
            }
            return
        }
        for (bot in bots) {
            val folder = SettingsRepo.watchFolderFor(settings, bot)
            if (folder.isBlank()) continue
            // The primary bot's legacy folder keeps the old "seen" set so
            // upgrades never re-queue videos that were already added.
            val seenKey = if (bot.watchFolderUri.isBlank()) "seen" else "seen_${bot.id}"
            scanFolder(ctx, folder, bot, settings, seenKey)
        }
    }

    private suspend fun scanFolder(
        ctx: Context,
        folderUri: String,
        bot: com.reelpilot.app.data.BotConfig?,
        settings: com.reelpilot.app.data.AppSettings,
        seenKey: String
    ) {
        try {
            val treeUri = Uri.parse(folderUri)
            val dir = DocumentFile.fromTreeUri(ctx, treeUri) ?: return
            if (!dir.exists() || !dir.canRead()) {
                AppLog.log("WATCH", "Watched folder unreadable — re-select it in Settings")
                return
            }

            val prefs = ctx.getSharedPreferences("watched", Context.MODE_PRIVATE)
            val seen = (prefs.getStringSet(seenKey, emptySet()) ?: emptySet()).toMutableSet()

            val dao = AppDatabase.get(ctx).queueDao()
            var added = 0
            val names = mutableListOf<String>()

            for (f in dir.listFiles()) {
                if (!f.isFile || !f.canRead()) continue
                val name = f.name ?: continue
                val lower = name.lowercase()
                if (VIDEO_EXT.none { lower.endsWith(it) }) continue
                val key = "$name:${f.length()}"
                if (key in seen) continue
                seen.add(key)

                try {
                    // Copy the file into Movies/ReelPilot so Instagram can read it.
                    val localUri = ctx.contentResolver.openInputStream(f.uri)?.use { input ->
                        YtDlpBridge.saveStreamToGallery(ctx, input, name, "video/mp4")
                    } ?: continue

                    val durMs = try {
                        val r = MediaMetadataRetriever()
                        r.setDataSource(ctx, Uri.parse(localUri))
                        val ms = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
                        r.release()
                        ms
                    } catch (e: Exception) { 0 }

                    dao.insert(QueueItem(
                        source = "gallery",
                        url = localUri,
                        title = name,
                        // Local videos post with their file name as the caption.
                        caption = name.substringBeforeLast('.').ifBlank { name },
                        chatId = bot?.lastChatId ?: settings.lastChatId,
                        status = Status.READY,
                        progress = 100,
                        localUri = localUri,
                        botId = bot?.id ?: ""
                    ))
                    names.add("$name${if (durMs > 0) " (${Format.duration(durMs)})" else ""}")
                    added++
                } catch (e: Exception) {
                    AppLog.log("WATCH", "Could not add $name: ${e.message}")
                }
            }

            prefs.edit().putStringSet(seenKey, seen).apply()

            if (added > 0) {
                QueueScheduler.reschedule(ctx)
                PostWorker.scheduleOneTime(ctx)
                val list = names.take(5).joinToString("\n") { "• $it" }
                val token = bot?.token ?: settings.botToken
                val chat = bot?.lastChatId ?: settings.lastChatId
                if (token.isNotBlank() && chat > 0) {
                    com.reelpilot.app.telegram.NotifyOutbox.enqueue(
                        ctx, chat,
                        "📂 $added new video${if (added > 1) "s" else ""} added from ${bot?.label() ?: "the"} watched folder:\n$list",
                        bot?.id ?: ""
                    )
                }
                AppLog.log("WATCH", "Auto-queued $added video(s) from ${bot?.label() ?: "legacy"} watched folder")
            }
        } catch (e: Exception) {
            AppLog.log("WATCH", "Folder scan failed: ${e.message}")
        }
    }
}
