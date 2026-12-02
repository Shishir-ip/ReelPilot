package com.reelpilot.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.reelpilot.app.data.AppSettings
import com.reelpilot.app.data.PageLinksStore
import com.reelpilot.app.data.SettingsRepo
import com.reelpilot.app.telegram.TgPollService
import com.reelpilot.app.worker.PageLinksEngine
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * "Add Page Links" — harvest reels from saved FB/IG pages into the normal
 * queue. The interval here is how often a new reel is ADDED to the queue;
 * actual posting timing stays with each bot's upload interval.
 */
@Composable
fun PageLinksScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings by SettingsRepo.get(context).flow.collectAsState(initial = AppSettings())
    val bots = SettingsRepo.effectiveBots(settings)

    var snap by remember { mutableStateOf(PageLinksStore.load(context)) }
    fun refresh() { snap = PageLinksStore.load(context) }

    var pagesInput by remember { mutableStateOf("") }
    var tokenInput by remember { mutableStateOf(snap.config.apifyToken) }
    var lineErrors by remember { mutableStateOf<List<String>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var startText by remember { mutableStateOf(PageLinksStore.fmtMinute(snap.config.startMinute)) }
    var intervalText by remember { mutableStateOf(snap.config.intervalMin.toString()) }
    var perDayText by remember { mutableStateOf(snap.config.perDay.toString()) }
    var maxDurText by remember { mutableStateOf(snap.config.maxDurationSec.toString()) }

    LaunchedEffect(Unit) {
        while (true) { refresh(); delay(3000) }
    }

    fun saveConfig(change: (com.reelpilot.app.data.PageLinksConfig) -> com.reelpilot.app.data.PageLinksConfig) {
        val s = PageLinksStore.load(context)
        PageLinksStore.save(context, PageLinksStore.Snapshot(change(s.config), s.pool, s.state, s.history, s.sentIds))
        refresh()
    }

    val cfg = snap.config
    val st = snap.state
    val nextDue = if (st.lastQueueMin >= 0) st.lastQueueMin + cfg.intervalMin else cfg.startMinute

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Add Page Links", style = MaterialTheme.typography.headlineMedium)
        Text(
            "Automatically collects reels from your saved pages and adds them to the normal queue. Posting times stay controlled by your upload interval.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        // ---- Master switch
        Card(Modifier.fillMaxWidth()) {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Enable page harvesting", style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (cfg.enabled) "Running — checks every minute" else "Off — saved pages and history are kept",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = cfg.enabled,
                    onCheckedChange = { on ->
                        saveConfig { it.copy(enabled = on) }
                        if (on) TgPollService.start(context)
                    }
                )
            }
        }
        if (cfg.enabled && cfg.apifyToken.isBlank()) {
            Text("⚠️ Enabled but no Apify token — nothing will be fetched.", color = MaterialTheme.colorScheme.error)
        }
        if (cfg.enabled && cfg.pages.isEmpty()) {
            Text("⚠️ Enabled but no pages saved — add at least one page below.", color = MaterialTheme.colorScheme.error)
        }

        // ---- Pages
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Pages", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Paste Facebook page / Instagram profile links, one per line. facebook.com/share/… links are resolved automatically.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = pagesInput,
                    onValueChange = { pagesInput = it },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 3,
                    placeholder = { Text("https://www.facebook.com/SomePage\nhttps://www.instagram.com/someprofile/") }
                )
                Button(
                    onClick = {
                        scope.launch {
                            busy = true
                            val errors = mutableListOf<String>()
                            val resolved = mutableListOf<String>()
                            pagesInput.lines().map { it.trim() }.filter { it.isNotEmpty() }.forEach { line ->
                                val (url, err) = PageLinksEngine.resolvePageUrl(line)
                                if (url != null) resolved.add(url) else errors.add(err ?: "invalid: $line")
                            }
                            if (resolved.isNotEmpty()) {
                                saveConfig { it.copy(pages = (it.pages + resolved).distinct()) }
                            }
                            lineErrors = errors
                            pagesInput = if (errors.isEmpty()) "" else pagesInput
                            busy = false
                        }
                    },
                    enabled = !busy && pagesInput.isNotBlank(),
                    modifier = Modifier.fillMaxWidth()
                ) { Text(if (busy) "Resolving…" else "Save pages") }
                lineErrors.forEach { Text("❌ $it", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                cfg.pages.forEach { page ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(page, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = { saveConfig { it.copy(pages = it.pages - page) } }) { Text("✕") }
                    }
                }
            }
        }

        // ---- Apify token
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Apify API token", style = MaterialTheme.typography.titleMedium)
                OutlinedTextField(
                    value = tokenInput,
                    onValueChange = { tokenInput = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    placeholder = { Text("apify_api_…") }
                )
                Button(
                    onClick = { saveConfig { it.copy(apifyToken = tokenInput.trim()) } },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Save token") }
            }
        }

        // ---- Which bot's queue
        if (bots.isNotEmpty()) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Add reels to which queue?", style = MaterialTheme.typography.titleMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        bots.forEach { b ->
                            val selected = cfg.botId == b.id || (cfg.botId.isBlank() && b.id == bots.first().id)
                            FilterChip(
                                selected = selected,
                                onClick = { saveConfig { it.copy(botId = b.id) } },
                                label = { Text(b.label()) }
                            )
                        }
                    }
                }
            }
        }

        // ---- Schedule
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Schedule", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Interval = how often a NEW reel is added to the queue. Upload timing is separate (your bot's posting interval).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = startText, onValueChange = { startText = it },
                    label = { Text("Start time (HH:MM)") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = intervalText, onValueChange = { intervalText = it },
                    label = { Text("Queue interval (minutes)") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = perDayText, onValueChange = { perDayText = it },
                    label = { Text("Reels per day") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = maxDurText, onValueChange = { maxDurText = it },
                    label = { Text("Max video duration (seconds)") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Button(
                    onClick = {
                        val parts = startText.trim().split(":")
                        val start = if (parts.size == 2) {
                            val h = parts[0].toIntOrNull(); val m = parts[1].toIntOrNull()
                            if (h != null && m != null && h in 0..23 && m in 0..59) h * 60 + m else null
                        } else null
                        saveConfig {
                            it.copy(
                                startMinute = start ?: it.startMinute,
                                intervalMin = intervalText.toIntOrNull()?.coerceIn(1, 1440) ?: it.intervalMin,
                                perDay = perDayText.toIntOrNull()?.coerceIn(1, 200) ?: it.perDay,
                                maxDurationSec = maxDurText.toIntOrNull()?.coerceIn(5, 3600) ?: it.maxDurationSec
                            )
                        }
                        startText = PageLinksStore.fmtMinute(PageLinksStore.load(context).config.startMinute)
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Save schedule") }
            }
        }

        // ---- Status
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Status", style = MaterialTheme.typography.titleMedium)
                Text("📦 Pool: ${snap.pool.size} reel(s) waiting", style = MaterialTheme.typography.bodyMedium)
                Text("📅 Queued today: ${st.queuedToday} / ${cfg.perDay}", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "⏭ Next queue slot: " + if (st.queuedToday >= cfg.perDay) "tomorrow" else PageLinksStore.fmtMinute(nextDue),
                    style = MaterialTheme.typography.bodyMedium
                )
                if (st.testPending) Text("🧪 Test running — fetching links, 1 reel will land in the queue shortly", style = MaterialTheme.typography.bodySmall)
                if (st.offline) Text("📡 offline — will retry", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                if (st.lastError.isNotBlank()) Text("⚠️ ${st.lastError}", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        onClick = { scope.launch { busy = true; PageLinksEngine.tick(context, forceHarvest = true); refresh(); busy = false } },
                        enabled = !busy && cfg.enabled && cfg.apifyToken.isNotBlank() && cfg.pages.isNotEmpty(),
                        modifier = Modifier.weight(1f)
                    ) { Text("Fetch links now") }
                    OutlinedButton(
                        onClick = { scope.launch { busy = true; PageLinksEngine.tick(context, forceQueueOne = true); refresh(); busy = false } },
                        enabled = !busy && cfg.enabled && cfg.apifyToken.isNotBlank() && cfg.pages.isNotEmpty(),
                        modifier = Modifier.weight(1f)
                    ) { Text("Test: add 1 to queue") }
                }
                Text(
                    "Fetch links = collect reel links from your pages into the pool. Test = put one reel into the queue right now — it downloads, gets a caption and shows in Queue exactly like a Telegram link.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (snap.history.isNotEmpty()) {
                    Text("Recently queued", style = MaterialTheme.typography.titleSmall)
                    snap.history.takeLast(10).reversed().forEach { h ->
                        val time = SimpleDateFormat("MMM d HH:mm", Locale.getDefault()).format(Date(h.time))
                        Text(
                            (if (h.ok) "✅ " else "❌ ") + h.title.take(60) + " · ${h.durationSec}s · $time",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}