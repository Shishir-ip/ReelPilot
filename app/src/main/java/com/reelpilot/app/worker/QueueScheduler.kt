package com.reelpilot.app.worker

import android.content.Context
import com.reelpilot.app.data.AppDatabase
import com.reelpilot.app.data.BotConfig
import com.reelpilot.app.data.SettingsRepo
import com.reelpilot.app.data.Status
import com.reelpilot.app.util.AppLog
import java.util.Calendar

/**
 * Assigns an upload slot to every downloaded (READY) video.
 *
 * Each bot has its OWN timeline and its OWN schedule mode:
 *  - interval: slots follow the interval (9:00 → 11:00 → 13:00 …);
 *  - times: one video at each configured daily time (e.g. 09:00 and 21:30
 *    every day); extra videos roll over to the next day's times.
 * Videos with a manually set time keep it, and automatic slots flow around
 * them. Deleting an item and calling [reschedule] again shifts the later
 * ones up automatically. Timelines of different bots may overlap — the
 * posting engine resolves clashes by bot serial, so nothing breaks.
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
            layout(dao, allReady, null, settings.intervalHours, settings.nextPostAt)
            return
        }
        for (bot in bots) {
            val ready = allReady.filter { SettingsRepo.ownsItem(bot, it, bots) }
            if (ready.isEmpty()) continue
            layout(dao, ready, bot, bot.intervalHours, bot.nextPostAt)
        }
    }

    private suspend fun layout(
        dao: com.reelpilot.app.data.QueueDao,
        ready: List<com.reelpilot.app.data.QueueItem>,
        bot: BotConfig?,
        intervalHours: Int,
        nextPostAt: Long
    ) {
        val fmt = java.text.SimpleDateFormat("MMM d HH:mm", java.util.Locale.getDefault())
        if (bot != null && bot.isTimesMode()) {
            // Daily fixed times: one video per time slot, oldest first.
            val minutes = bot.timesMinutes()
            var cursor = System.currentTimeMillis()
            for (item in ready.sortedBy { it.createdAt }) {
                if (item.postAt > 0) {
                    // Manually pinned time: keep it, later slots flow after it.
                    cursor = maxOf(cursor, item.postAt)
                } else {
                    val slot = nextSlotAfter(minutes, cursor)
                    dao.setPostAt(item.id, slot)
                    AppLog.log("QUEUE", "Slot for \"${item.title}\": ${fmt.format(java.util.Date(slot))}")
                    cursor = slot
                }
            }
            return
        }
        val intervalMs = intervalHours * 60 * 60 * 1000L
        var slot = maxOf(nextPostAt, System.currentTimeMillis())
        for (item in ready.sortedBy { it.createdAt }) {
            if (item.postAt > 0) {
                // Manually pinned time: keep it, next automatic slot flows after it.
                slot = maxOf(slot, item.postAt + intervalMs)
            } else {
                dao.setPostAt(item.id, slot)
                AppLog.log("QUEUE", "Slot for \"${item.title}\": ${fmt.format(java.util.Date(slot))}")
                slot += intervalMs
            }
        }
    }

    /**
     * The next daily time slot strictly AFTER [after] (epoch millis).
     * [minutes] = sorted minutes-of-day. Searches today, then the next days.
     */
    fun nextSlotAfter(minutes: List<Int>, after: Long): Long {
        if (minutes.isEmpty()) return after + 2 * 60 * 60 * 1000L
        for (dayOffset in 0..7) {
            for (m in minutes) {
                val c = Calendar.getInstance().apply {
                    timeInMillis = after
                    add(Calendar.DAY_OF_YEAR, dayOffset)
                    set(Calendar.HOUR_OF_DAY, m / 60)
                    set(Calendar.MINUTE, m % 60)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }
                if (c.timeInMillis > after) return c.timeInMillis
            }
        }
        return after + 24 * 60 * 60 * 1000L
    }

    /** The first daily time slot AT or AFTER [at] (used by Reconstruct). */
    fun firstSlotAtOrAfter(minutes: List<Int>, at: Long): Long {
        if (minutes.isEmpty()) return at
        for (dayOffset in 0..7) {
            for (m in minutes) {
                val c = Calendar.getInstance().apply {
                    timeInMillis = at
                    add(Calendar.DAY_OF_YEAR, dayOffset)
                    set(Calendar.HOUR_OF_DAY, m / 60)
                    set(Calendar.MINUTE, m % 60)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }
                if (c.timeInMillis >= at) return c.timeInMillis
            }
        }
        return at
    }
}
