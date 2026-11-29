package com.reelpilot.app.worker

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.reelpilot.app.data.AppDatabase
import com.reelpilot.app.data.QueueItem
import com.reelpilot.app.data.SettingsRepo
import com.reelpilot.app.data.Status
import com.reelpilot.app.python.ProgressBridge
import com.reelpilot.app.telegram.TelegramClient
import com.reelpilot.app.util.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Downloads a queued item (yt-dlp for links, bot API for direct files). */
class DownloadWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val id = inputData.getLong("itemId", -1)
        if (id < 0) return Result.success()
        val dao = AppDatabase.get(applicationContext).queueDao()
        val item = dao.byId(id) ?: return Result.success()
        if (item.status != Status.QUEUED) return Result.success()

        dao.setStatus(id, Status.DOWNLOADING)
        AppLog.log("DL", "Starting: ${item.title}")

        try {
            val uri = when (item.source) {
                "file" -> downloadTelegramFile(item)
                else -> downloadLink(item)
            }
            dao.markDownloaded(id, uri)

            // Assign its slot in the schedule and report the exact time.
            QueueScheduler.reschedule(applicationContext)
            val fresh = dao.byId(id)
            val slot = fresh?.postAt ?: 0
            val immediate = slot <= System.currentTimeMillis() + 60_000
            val whenText = if (immediate)
                "as soon as possible"
            else
                SimpleDateFormat("EEE HH:mm", Locale.getDefault()).format(Date(slot))
            val durText = fresh?.localUri?.let { uri ->
                try {
                    val r = android.media.MediaMetadataRetriever()
                    r.setDataSource(applicationContext, android.net.Uri.parse(uri))
                    val ms = r.extractMetadata(
                        android.media.MediaMetadataRetriever.METADATA_KEY_DURATION
                    )?.toLongOrNull() ?: 0
                    r.release()
                    if (ms > 0) "\n⏱ Length: ${ms / 60000}:${String.format(Locale.getDefault(), "%02d", (ms / 1000) % 60)}" else ""
                } catch (e: Exception) { "" }
            } ?: ""
            val hint = if (immediate) {
                val pos = dao.activeItems().indexOfFirst { it.id == id } + 1
                "\n💡 Prefer a set time? Reply /time $pos HH:MM — later videos follow the interval from it."
            } else ""
            val s = SettingsRepo.get(applicationContext).current()
            val client = TelegramClient(SettingsRepo.botFor(s, item.botId)?.token ?: s.botToken)
            client.sendMessage(
                item.chatId,
                "✅ Downloaded: ${item.title}\n⏰ Will post at: $whenText$durText$hint"
            )
            // Post right away when it's due (first post / elapsed interval);
            // later queued items still wait for the configured interval.
            // Test items bypass the interval entirely and post immediately.
            if (item.title.startsWith("[TEST]")) {
                dao.setPostAt(item.id, System.currentTimeMillis())
                QueueScheduler.reschedule(applicationContext)
                PostWorker.scheduleOneTime(applicationContext, forceNow = true)
            } else if (item.title.startsWith("[FLOW]")) {
                // Recording material — never posted.
                client.sendMessage(
                    item.chatId,
                    "🎬 Video ready for flow recording.\nOpen ReelPilot → Settings → Manual flow → pick it from the gallery → Start recorder."
                )
            } else {
                PostWorker.scheduleOneTime(applicationContext)
            }
        } catch (e: Exception) {
            AppLog.log("DL", "Failed: ${e.message}")
            dao.markFailed(id, e.message?.take(300))
            val s = SettingsRepo.get(applicationContext).current()
            TelegramClient(SettingsRepo.botFor(s, item.botId)?.token ?: s.botToken)
                .sendMessage(item.chatId, "❌ Download failed: ${e.message?.take(200)}")
        }
        return Result.success()
    }

    private suspend fun downloadLink(item: QueueItem): String = coroutineScope {
        val dao = AppDatabase.get(applicationContext).queueDao()
        val job = launch(Dispatchers.IO) {
            while (isActive) {
                // Column-only update: never touch status/caption fields that
                // the parallel CaptionWorker may be writing at the same time.
                dao.setProgress(item.id, ProgressBridge.progress.value)
                delay(3000)
            }
        }
        try {
            YtDlpBridge.downloadAndSave(applicationContext, item.url).first
        } finally {
            // Wait for the poller to fully stop before the caller marks the
            // item READY — a lingering poll used to revert READY→DOWNLOADING.
            job.cancelAndJoin()
        }
    }

    private suspend fun downloadTelegramFile(item: QueueItem): String {
        val s = SettingsRepo.get(applicationContext).current()
        // The file id belongs to the bot that received it — use that token.
        val client = TelegramClient(SettingsRepo.botFor(s, item.botId)?.token ?: s.botToken)
        val url = client.fileUrl(item.url)
        val tmp = File(applicationContext.cacheDir, "tg_${item.id}.mp4")
        client.downloadFile(url, tmp)
        val uri = YtDlpBridge.saveDownloadedFile(applicationContext, tmp, item.title)
        tmp.delete()
        return uri
    }
}
