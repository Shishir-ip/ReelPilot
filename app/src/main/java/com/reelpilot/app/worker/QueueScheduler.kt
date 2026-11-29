package com.reelpilot.app.worker

import android.content.Context
import com.reelpilot.app.data.AppDatabase
import com.reelpilot.app.data.SettingsRepo
import com.reelpilot.app.data.Status
import com.reelpilot.app.util.AppLog

/**
 * Assigns an upload slot to every downloaded (READY) video.
 *
 * Each bot has its OWN timeline: its interval and its next-post clock.
 * Slots follow the interval: 9:00 → 11:00 → 13:00 … Videos with a manually
 * set time keep it, and automatic slots flow around them. Deleting an item
 * and calling [reschedule] again shifts the later ones up automatically.
 * Timelines of different bots may overlap — the posting engine resolves
 * clashes by bot serial, so nothing breaks.
 */
object QueueScheduler {

    suspend fun reschedule(context: Context) {
        val ctx = context.applicationContext
        val dao = AppDatabase.get(ctx).queueDao()
        val settings = SettingsRepo.get(ctx).current()

        // [FLOW] items are recording material only — they never get a slot.
        val allReady = dao.byStatus(Status.READY)
            .filter { !it.title.startsWith("[FLOW]") }
        if (allReady.isEmpty()) return

        val bots = SettingsRepo.effectiveBots(settings)
        if (bots.isEmpty()) {
            // No bot configured yet — one legacy timeline for everything.
            layout(dao, allReady, settings.intervalHours, settings.nextPostAt)
            return
        }
        for (bot in bots) {
            val ready = allReady.filter { SettingsRepo.ownsItem(bot, it, bots) }
            if (ready.isEmpty()) continue
            layout(dao, ready, bot.intervalHours, bot.nextPostAt)
        }
    }

    private suspend fun layout(
        dao: com.reelpilot.app.data.QueueDao,
        ready: List<com.reelpilot.app.data.QueueItem>,
        intervalHours: Int,
        nextPostAt: Long
    ) {
        val intervalMs = intervalHours * 60 * 60 * 1000L
        var slot = maxOf(nextPostAt, System.currentTimeMillis())
        for (item in ready.sortedBy { it.createdAt }) {
            if (item.postAt > 0) {
                // Manually pinned time: keep it, next automatic slot flows after it.
                slot = maxOf(slot, item.postAt + intervalMs)
            } else {
                dao.setPostAt(item.id, slot)
                AppLog.log("QUEUE", "Slot for \"${item.title}\": ${java.text.SimpleDateFormat("MMM d HH:mm", java.util.Locale.getDefault()).format(java.util.Date(slot))}")
                slot += intervalMs
            }
        }
    }
}
