package com.reelpilot.app.telegram

import android.content.Context
import com.reelpilot.app.data.AppDatabase
import com.reelpilot.app.data.SettingsRepo
import com.reelpilot.app.data.Status
import com.reelpilot.app.util.AppLog
import com.reelpilot.app.worker.PostWorker
import com.reelpilot.app.worker.QueueScheduler
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** Remote control for ReelPilot, typed straight into the bot chat. */
object TelegramCommands {

    private val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val dayFmt = SimpleDateFormat("EEE HH:mm", Locale.getDefault())

    private fun fmt(postAt: Long): String =
        if (postAt <= System.currentTimeMillis() + 60_000) "now"
        else dayFmt.format(Date(postAt))

    /** Returns true if the text was a bot command (and has been handled).
     *  Queue commands (/list, /remove, /time, …) apply to THIS bot's queue. */
    suspend fun handle(
        context: Context,
        client: TelegramClient,
        chat: Long,
        text: String,
        bot: com.reelpilot.app.data.BotConfig
    ): Boolean {
        val trimmed = text.trim()
        if (!trimmed.startsWith("/")) return false
        val parts = trimmed.split(Regex("\\s+"))
        val dao = AppDatabase.get(context).queueDao()
        val settings = SettingsRepo.get(context).current()
        val bots = SettingsRepo.effectiveBots(settings)
        fun mine(items: List<com.reelpilot.app.data.QueueItem>) =
            items.filter { SettingsRepo.ownsItem(bot, it, bots) }

        when (parts[0].lowercase().substringBefore("@")) {
            "/start", "/help" -> client.sendMessage(chat, HELP)

            "/list" -> {
                val active = mine(dao.activeItems())
                if (active.isEmpty()) {
                    client.sendMessage(chat, "📭 Queue is empty.\nSend a video link to add one.")
                    return true
                }
                val sb = StringBuilder("📋 Queue — ${bot.label()} (${active.size}):\n\n")
                active.forEachIndexed { i, item ->
                    // Caption first (generated → sent text → title), then the
                    // upload time, then the link — one per line.
                    val cap = item.generatedCaption.ifBlank { item.caption.ifBlank { item.title } }
                        .replace(Regex("\\s+"), " ").trim().take(150)
                    val slot = when {
                        item.status == Status.READY || item.status == Status.POSTING -> fmt(item.postAt)
                        item.status == Status.FAILED -> "❌ failed: ${item.error?.take(60)}"
                        else -> "⏳ downloading… ${item.progress}%"
                    }
                    val link = if (item.source == "link") item.url else "(video file)"
                    sb.append("${i + 1}. $cap\n$slot\n$link\n\n")
                    if (sb.length > 3300) {
                        sb.append("…and ${active.size - i - 1} more")
                        return@forEachIndexed
                    }
                }
                client.sendMessage(chat, sb.toString())
            }

            "/status" -> {
                val active = mine(dao.activeItems())
                val ready = active.filter { it.status == Status.READY }
                val next = ready.minOfOrNull { it.postAt.takeIf { p -> p > 0 } ?: Long.MAX_VALUE }
                val lastPosted = mine(dao.byStatus(Status.POSTED)).maxByOrNull { it.createdAt }
                val sb = StringBuilder()
                sb.append("📊 ReelPilot status — ${bot.label()} (serial ${bot.serial})\n\n")
                sb.append("▶️ Auto-post: ${if (settings.autoPost) "ON" else "OFF"}\n")
                sb.append("⏰ Schedule: ${bot.scheduleLabel()}\n")
                sb.append("🎯 Apps: ${SettingsRepo.parseTargets(bot.targets).joinToString(", ") { PostWorker.appLabel(context, it) }}\n")
                sb.append("📥 Queue: ${active.size} waiting (${ready.size} ready to post)\n")
                sb.append("📅 Next upload: ${next?.let { fmt(it) } ?: "—"}\n")
                lastPosted?.let {
                    sb.append("✅ Last posted: ${it.title.take(60)}\n")
                }
                sb.append("🌐 ${if (hasNetwork(context)) "Online" else "Offline — waiting for connection"}")
                client.sendMessage(chat, sb.toString())
            }

            "/remove" -> {
                val n = parts.getOrNull(1)?.toIntOrNull()
                if (n == null || n < 1) {
                    client.sendMessage(chat, "Usage: /remove 2  (number from /list)")
                    return true
                }
                val active = mine(dao.activeItems())
                if (n > active.size) {
                    client.sendMessage(chat, "No item #$n — only ${active.size} in queue. See /list")
                    return true
                }
                val item = active[n - 1]
                dao.delete(item.id)
                QueueScheduler.reschedule(context)
                client.sendMessage(chat, "🗑️ Removed: ${item.title}\nLater videos shifted up.")
            }

            "/regenerate", "/regen" -> {
                val n = parts.getOrNull(1)?.toIntOrNull()
                if (n == null || n < 1) {
                    client.sendMessage(chat, "Usage: /regenerate 2  (number from /list)\nGenerates a fresh caption with your enabled methods.")
                    return true
                }
                val active = mine(dao.activeItems())
                if (n > active.size) {
                    client.sendMessage(chat, "No item #$n — only ${active.size} in queue. See /list")
                    return true
                }
                val item = active[n - 1]
                if (item.source != "link") {
                    client.sendMessage(chat, "ℹ️ #$n is a local video (gallery/file) — there is no link to fetch a caption from.\nIts caption is its file name; edit it in the app Queue or set a default with /caption.")
                    return true
                }
                if (item.captionStatus == "pending") {
                    client.sendMessage(chat, "⏳ #$n is already generating a caption — check /list in a moment.")
                    return true
                }
                dao.setCaptionStatus(item.id, "pending")
                com.reelpilot.app.worker.CaptionWorker.enqueue(context, item.id)
                client.sendMessage(chat, "✍️ Generating a new caption for #$n using your enabled methods…\nYou'll get it here when it's ready (also in /list and the app Queue).")
            }

            "/clear" -> {
                val items = mine(dao.activeItems())
                items.forEach { dao.delete(it.id) }
                QueueScheduler.reschedule(context)
                client.sendMessage(chat, "🧹 Cleared ${items.size} waiting videos from ${bot.label()}'s queue.")
            }

            "/postnow" -> {
                PostWorker.scheduleOneTime(context, forceNow = true)
                client.sendMessage(chat, "⚡ Posting check started — bots upload in serial order (this bot is #${bot.serial}).")
            }

            "/interval" -> {
                val h = parts.getOrNull(1)?.toIntOrNull()
                if (h == null || h < 1 || h > 72) {
                    client.sendMessage(chat, "Usage: /interval 3   (1–72 hours)")
                    return true
                }
                SettingsRepo.get(context).updateBot(bot.copy(intervalHours = h, scheduleMode = "interval"))
                QueueScheduler.reschedule(context)
                PostWorker.scheduleOneTime(context)
                client.sendMessage(chat, "⏰ ${bot.label()} interval set: every $h hour(s). Its queue re-slotted.")
            }

            "/time" -> {
                val n = parts.getOrNull(1)?.toIntOrNull()
                val hm = parts.getOrNull(2) ?: ""
                if (n == null || !Regex("^\\d{1,2}[:.]\\d{2}$").matches(hm)) {
                    client.sendMessage(chat, "Usage: /time 2 17:30   (item # from /list)")
                    return true
                }
                val active = mine(dao.activeItems())
                if (n > active.size) {
                    client.sendMessage(chat, "No item #$n — only ${active.size} in queue. See /list")
                    return true
                }
                val p = hm.split(":", ".")
                val item = active[n - 1]
                val newTime = Calendar.getInstance().apply {
                    set(Calendar.HOUR_OF_DAY, p[0].toInt())
                    set(Calendar.MINUTE, p[1].toInt())
                    set(Calendar.SECOND, 0)
                    if (timeInMillis <= System.currentTimeMillis()) add(Calendar.DAY_OF_YEAR, 1)
                }.timeInMillis
                dao.setPostAt(item.id, newTime)
                QueueScheduler.reschedule(context)
                PostWorker.scheduleOneTime(context)
                client.sendMessage(chat, "📅 \"${item.title.take(50)}\" will post at ${timeFmt.format(Date(newTime))}")
            }

            "/caption" -> {
                val caption = parts.drop(1).joinToString(" ").take(500)
                SettingsRepo.get(context).setCaption(caption)
                client.sendMessage(
                    chat,
                    if (caption.isBlank()) "✏️ Default caption cleared."
                    else "✏️ Default caption set:\n\n$caption"
                )
            }

            "/battery" -> {
                client.sendMessage(
                    chat,
                    com.reelpilot.app.worker.Maintenance.batteryText(context) +
                        "\n🪨 Low-battery alert at ${settings.batteryAlertPct}%"
                )
            }

            "/storage" -> {
                client.sendMessage(
                    chat,
                    com.reelpilot.app.worker.Maintenance.storageText() +
                        "\n🗑 Auto-delete: " + if (settings.autoDeleteDays > 0)
                        "posted videos kept ${settings.autoDeleteDays} day(s)"
                    else "off"
                )
            }

            "/api" -> {
                val sb = StringBuilder("🔑 Caption API keys\n")
                val pools = listOf(
                    "CaptAPI (tokens)" to SettingsRepo.parseCaptionApis(settings.captApis),
                    "Gemini (requests)" to SettingsRepo.parseCaptionApis(settings.geminiApis),
                    "SocialKit (credits)" to SettingsRepo.parseCaptionApis(settings.captionApis)
                )
                var any = false
                pools.forEach { (label, apis) ->
                    if (apis.isNotEmpty()) {
                        any = true
                        sb.append("\n$label:\n")
                        apis.forEachIndexed { i, a ->
                            sb.append("${i + 1}. ${a.name} — ${a.used}/${a.limit} used, ${a.limit - a.used} left\n")
                        }
                    }
                }
                if (!any) {
                    client.sendMessage(chat, "🔑 No caption API keys added yet.\nAdd them in the app's Caption tab.")
                    return true
                }
                val methods = SettingsRepo.enabledMethods(settings)
                sb.append("\n⚙️ Methods on: ${methods.joinToString(" → ") { com.reelpilot.app.worker.CaptionGenerator.methodLabel(it) }}")
                sb.append("\n💡 Keys rotate randomly while credit remains; methods fall back in order.")
                client.sendMessage(chat, sb.toString())
            }

            "/done" -> {
                val posted = mine(dao.byStatus(Status.POSTED))
                if (posted.isEmpty()) {
                    client.sendMessage(chat, "Nothing posted yet.")
                    return true
                }
                val sb = StringBuilder("✅ Recently posted:\n\n")
                posted.takeLast(10).reversed().forEach { sb.append("• ${it.title.take(70)}\n") }
                client.sendMessage(chat, sb.toString())
            }

            "/logs" -> {
                val lines = AppLog.lines.value.take(15).reversed()
                client.sendMessage(chat, if (lines.isEmpty()) "Log is empty." else "🧾 Last events:\n\n${lines.joinToString("\n")}")
            }

            else -> client.sendMessage(chat, "Unknown command. Send /help")

        }
        return true
    }

    private fun hasNetwork(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private val HELP = """
        🤖 ReelPilot commands

        /list — queue: caption, upload time, link
        /status — next upload, counts, interval
        /remove 2 — remove video #2 from queue
        /regenerate 2 — generate a fresh caption for #2
        /clear — remove all waiting videos
        /time 2 17:30 — change upload time of #2
        /postnow — post the next video immediately
        /interval 3 — set posting interval (1–72 h)
        /caption text — set default caption
        /battery — phone battery level
        /storage — free storage space
        /api — caption API keys: credits used and left
        /done — recently posted videos
        /logs — last events

        📥 Just send any video link to queue it.
        🤖 Each bot has its own queue — commands apply to the bot you message.
        Bots upload in serial order; set apps/interval per bot in the app Settings.
    """.trimIndent()
}
