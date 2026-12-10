package com.reelpilot.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.reelpilot.app.data.AppSettings
import com.reelpilot.app.data.BotConfig
import com.reelpilot.app.data.SettingsRepo
import com.reelpilot.app.telegram.TelegramClient
import com.reelpilot.app.telegram.TgPollService
import com.reelpilot.app.worker.PostWorker
import com.reelpilot.app.worker.QueueScheduler
import kotlinx.coroutines.launch

/**
 * Manage multiple Telegram bots. Each bot has its own queue, its own target
 * apps and its own posting interval. Uploads run in serial order — when two
 * bots' times clash, the lower serial finishes all its apps first and the
 * other follows right after. Caption methods are shared by all bots.
 */
@Composable
fun BotsCard(onToast: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings by SettingsRepo.get(context).flow.collectAsState(initial = AppSettings())
    val bots = SettingsRepo.effectiveBots(settings)

    var editing by remember { mutableStateOf<BotConfig?>(null) }
    var adding by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<BotConfig?>(null) }

    fun afterChange() {
        scope.launch {
            runCatching { TgPollService.start(context) }
            QueueScheduler.reschedule(context)
            PostWorker.scheduleOneTime(context)
        }
    }

    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Telegram bots", style = MaterialTheme.typography.titleMedium)
            Text(
                "Each bot has its own queue. Uploads run in serial order (#1 first) — a time clash between bots never breaks anything. Each bot posts to its own selected apps, either at an interval or at specific daily times you choose; caption methods are shared.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (bots.isEmpty()) {
                Text(
                    "No bot yet — add your first bot token to start.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error
                )
            }
            bots.forEach { bot ->
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        "#${bot.serial}",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(end = 10.dp)
                    )
                    Column(Modifier.weight(1f)) {
                        Text(bot.label(), style = MaterialTheme.typography.bodyLarge)
                        Text(
                            "${bot.scheduleLabel()} · ${SettingsRepo.parseTargets(bot.targets).size} app(s) · ${bot.token.take(8)}…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    TextButton(onClick = { editing = bot }) { Text("Edit") }
                    TextButton(onClick = { deleting = bot }) { Text("🗑") }
                }
            }
            OutlinedButton(onClick = { adding = true }, modifier = Modifier.fillMaxWidth()) {
                Text("➕ Add bot")
            }
        }
    }

    if (adding || editing != null) {
        BotEditDialog(
            bot = editing,
            defaultInterval = settings.intervalHours,
            defaultTargets = settings.targets,
            onDismiss = { adding = false; editing = null },
            onToast = onToast,
            onSave = { b ->
                scope.launch {
                    SettingsRepo.get(context).updateBot(b)
                    onToast("Bot saved ✓")
                    afterChange()
                }
                adding = false
                editing = null
            }
        )
    }

    deleting?.let { bot ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Remove ${bot.label()}?") },
            text = { Text("Its queued videos move to the primary bot's queue (#1). The bot token is removed from the app.") },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        SettingsRepo.get(context).removeBot(bot.id)
                        onToast("Bot removed")
                        afterChange()
                    }
                    deleting = null
                }) { Text("Remove") }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } }
        )
    }
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun BotEditDialog(
    bot: BotConfig?,
    defaultInterval: Int,
    defaultTargets: String,
    onDismiss: () -> Unit,
    onSave: (BotConfig) -> Unit,
    onToast: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf(bot?.name ?: "") }
    var token by remember { mutableStateOf(bot?.token ?: "") }
    var serial by remember { mutableStateOf((bot?.serial ?: 1).toString()) }
    var interval by remember { mutableStateOf(bot?.intervalHours ?: defaultInterval) }
    var mode by remember { mutableStateOf(bot?.scheduleMode ?: "interval") }
    var times by remember {
        mutableStateOf(
            (bot?.postTimes ?: "").split(',')
                .map { it.trim() }
                .filter { Regex("^\\d{1,2}:\\d{2}$").matches(it) }
                .distinct()
                .sorted()
        )
    }
    var showTimePicker by remember { mutableStateOf(false) }
    var prompt by remember { mutableStateOf(bot?.prompt ?: "") }
    var targets by remember {
        mutableStateOf(SettingsRepo.parseTargets(bot?.targets ?: defaultTargets).toSet())
    }
    var showAppPicker by remember { mutableStateOf(false) }

    val known = listOf(
        "com.instagram.android" to "Instagram",
        "com.google.android.youtube" to "YouTube",
        "com.facebook.katana" to "Facebook",
        "com.zhiliaoapp.musically" to "TikTok",
        "com.snapchat.android" to "Snapchat"
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (bot == null) "Add bot" else "Edit ${bot.label()}") },
        text = {
            Column(
                Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = name, onValueChange = { name = it },
                    label = { Text("Name (optional)") },
                    modifier = Modifier.fillMaxWidth(), singleLine = true
                )
                OutlinedTextField(
                    value = token, onValueChange = { token = it },
                    label = { Text("Bot token") },
                    placeholder = { Text("123456:ABC-DEF… from @BotFather") },
                    modifier = Modifier.fillMaxWidth(), singleLine = true
                )
                TextButton(
                    onClick = {
                        scope.launch {
                            try {
                                val u = TelegramClient(token.trim()).validate()
                                if (name.isBlank()) name = u
                                onToast("Bot @$u connected ✓")
                            } catch (e: Exception) {
                                onToast("Failed: ${e.message?.take(80)}")
                            }
                        }
                    },
                    enabled = token.isNotBlank()
                ) { Text("Test connection") }
                OutlinedTextField(
                    value = serial, onValueChange = { serial = it.filter { c -> c.isDigit() }.take(2) },
                    label = { Text("Serial (upload order — 1 goes first)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(), singleLine = true
                )
                Text("Upload schedule (only this bot):", style = MaterialTheme.typography.bodyMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    androidx.compose.material3.FilterChip(
                        selected = mode == "interval",
                        onClick = { mode = "interval" },
                        label = { Text("⏱ Interval") }
                    )
                    androidx.compose.material3.FilterChip(
                        selected = mode == "times",
                        onClick = { mode = "times" },
                        label = { Text("🕐 Specific times") }
                    )
                }
                if (mode == "interval") {
                    Text("Posting interval: ${interval}h", style = MaterialTheme.typography.bodyMedium)
                    Slider(
                        value = interval.toFloat(),
                        onValueChange = { interval = it.toInt() },
                        valueRange = 1f..48f,
                        steps = 46
                    )
                } else {
                    Text(
                        "One video at each time below, every day. More videos than times roll over to the next day.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (times.isEmpty()) {
                        Text(
                            "No times yet — add at least one.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    times.forEach { t ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("🕐 $t", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                            TextButton(onClick = { times = times - t }) { Text("🗑") }
                        }
                    }
                    OutlinedButton(onClick = { showTimePicker = true }, modifier = Modifier.fillMaxWidth()) {
                        Text("➕ Add a daily time")
                    }
                }
                Text("Post to apps (only this bot):", style = MaterialTheme.typography.bodyMedium)
                val customPkgs = targets.filter { pkg -> known.none { it.first == pkg } }
                val appRows = known + customPkgs.map { it to PostWorker.appLabel(context, it) }
                appRows.forEach { (pkg, label) ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = pkg in targets,
                            onCheckedChange = { on ->
                                targets = if (on) targets + pkg else targets - pkg
                            }
                        )
                        Text(label, style = MaterialTheme.typography.bodyLarge)
                    }
                }
                OutlinedButton(onClick = { showAppPicker = true }, modifier = Modifier.fillMaxWidth()) {
                    Text("➕ Other app from the app list")
                }
                Text(
                    "Each bot has its own app selection. Flows are shared by all bots (Settings → Apps).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = prompt, onValueChange = { prompt = it },
                    label = { Text("Caption prompt (optional)") },
                    placeholder = { Text("Blank = shared prompt from the Caption tab") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 3
                )
                Text(
                    "This bot's videos are captioned with the same methods and API keys as every other bot, but using this prompt instead of the shared one.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (token.isBlank()) { onToast("Paste the bot token first"); return@TextButton }
                if (targets.isEmpty()) { onToast("Select at least one app"); return@TextButton }
                if (mode == "times" && times.isEmpty()) { onToast("Add at least one daily time"); return@TextButton }
                onSave(
                    BotConfig(
                        id = bot?.id ?: ("b" + System.currentTimeMillis()),
                        token = token.trim(),
                        name = name.trim(),
                        serial = serial.toIntOrNull()?.coerceIn(1, 99) ?: 1,
                        intervalHours = interval,
                        scheduleMode = mode,
                        postTimes = times.sorted().joinToString(","),
                        targets = targets.joinToString(","),
                        nextPostAt = bot?.nextPostAt ?: 0L,
                        lastChatId = bot?.lastChatId ?: 0L,
                        prompt = prompt.trim(),
                        watchFolderUri = bot?.watchFolderUri ?: ""
                    )
                )
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )

    if (showTimePicker) {
        val now = remember { java.util.Calendar.getInstance() }
        val tpState = androidx.compose.material3.rememberTimePickerState(
            initialHour = now.get(java.util.Calendar.HOUR_OF_DAY),
            initialMinute = now.get(java.util.Calendar.MINUTE),
            is24Hour = true
        )
        AlertDialog(
            onDismissRequest = { showTimePicker = false },
            title = { Text("Add a daily posting time") },
            text = { androidx.compose.material3.TimePicker(state = tpState) },
            confirmButton = {
                TextButton(onClick = {
                    val t = "%02d:%02d".format(tpState.hour, tpState.minute)
                    if (t !in times) times = (times + t).sorted()
                    showTimePicker = false
                }) { Text("Add") }
            },
            dismissButton = { TextButton(onClick = { showTimePicker = false }) { Text("Cancel") } }
        )
    }

    if (showAppPicker) {
        val pm = context.packageManager
        val apps = remember {
            pm.queryIntentActivities(
                android.content.Intent(android.content.Intent.ACTION_MAIN)
                    .addCategory(android.content.Intent.CATEGORY_LAUNCHER), 0
            ).map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
                .filter { (pkg, _) -> pkg != context.packageName && known.none { it.first == pkg } }
                .distinctBy { it.first }
                .sortedBy { it.second.lowercase() }
        }
        AlertDialog(
            onDismissRequest = { showAppPicker = false },
            title = { Text("Pick an app") },
            text = {
                LazyColumn(Modifier.heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    items(apps) { (pkg, label) ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    targets = if (pkg in targets) targets - pkg else targets + pkg
                                    showAppPicker = false
                                }
                                .padding(8.dp)
                        ) {
                            Text(label, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showAppPicker = false }) { Text("Close") } }
        )
    }
}