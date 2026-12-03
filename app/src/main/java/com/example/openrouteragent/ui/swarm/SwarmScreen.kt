package com.example.openrouteragent.ui.swarm

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.openrouteragent.AgentViewModel
import com.example.openrouteragent.StudioHairlineWidth
import com.example.openrouteragent.data.swarm.*

private val tabs = listOf("Team", "Timeline", "Stats")
private val terminal = setOf("COMPLETED", "ERROR", "STOPPED", "CANCELLED")

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun SwarmScreen(agent: AgentViewModel, onBack: () -> Unit, onSettings: () -> Unit, vm: SwarmViewModel = viewModel()) {
    val ui by vm.state.collectAsState()
    val busy by vm.busy.collectAsState()
    val notice by vm.notice.collectAsState()
    val configured by vm.configured.collectAsState()
    val owner = LocalContext.current as? LifecycleOwner
    DisposableEffect(owner, vm) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) vm.resume() }
        owner?.lifecycle?.addObserver(observer)
        if (owner == null) vm.resume()
        onDispose { owner?.lifecycle?.removeObserver(observer) }
    }
    var launch by remember { mutableStateOf(false) }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var selected by remember { mutableStateOf<String?>(null) }
    var edge by remember { mutableStateOf<Pair<String, String>?>(null) }
    var stopConfirm by remember { mutableStateOf(false) }
    val live = ui.snapshot
    val snap = ui.visible
    val running = live?.run?.status in setOf("RUNNING", "PAUSED")
    BackHandler(onBack = onBack)
    // Questions reach the phone as notifications, so ask for the permission once a run is live.
    com.example.openrouteragent.NotificationPermissionPrompt(running)
    Scaffold(topBar = {
        TopAppBar(title = {
            Column {
                Text("Swarm", style = MaterialTheme.typography.titleLarge)
                live?.run?.goal?.takeIf { it.isNotBlank() }?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
                        overflow = TextOverflow.Ellipsis)
                }
            }
        }, navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            actions = {
                if (live != null && !running) IconButton(onClick = { launch = true }, enabled = !busy) { Icon(Icons.Default.Add, "New swarm") }
                IconButton(onClick = onSettings) { Icon(Icons.Default.Settings, "Server") }
            })
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            notice?.let { NoticeBanner(it) }
            when {
                live == null && busy && configured == null -> HeaderSkeleton()
                live == null -> HeroEmpty(configured != false, busy, onLaunch = { launch = true }, onSettings = onSettings)
                else -> RunHeader(ui, live, running, busy, onPauseToggle = {
                    vm.interject(SwarmInterject(if (live.run.status == "PAUSED") "RESUME_ALL" else "PAUSE_ALL"))
                }, onStop = { stopConfirm = true }, onNew = { launch = true })
            }
            if (snap != null && live != null) {
                if (ui.replayIndex == null) SwarmQuestionsBanner(live.pending, live.nodes.associate { it.id to it.name },
                    onOpen = { selected = it; edge = null })
                SecondaryTabRow(selectedTabIndex = tab, containerColor = MaterialTheme.colorScheme.surface) {
                    tabs.forEachIndexed { i, name -> Tab(tab == i, { tab = i }, text = { Text(name) }) }
                }
                if (ui.replayIndex != null) ReplayStrip(snap.lastEventId) { vm.replay(null) }
                AnimatedContent(tab, Modifier.weight(1f).fillMaxWidth(), transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "tab") { t ->
                    Box(Modifier.fillMaxSize().padding(bottom = 8.dp)) {
                        when (t) {
                            0 -> SwarmTopologyCanvas(snap, ui.replayEvents, ui.replayIndex == null, { selected = it; edge = null }, { edge = it; selected = null })
                            1 -> SwarmTimelineView(ui, vm::replay)
                            else -> SwarmAnalyticsView(snap)
                        }
                    }
                }
            }
        }
    }
    if (launch) SwarmLauncherSheet(agent, vm, { launch = false }) { launch = false; vm.launch(it, agent.config.apiKey) }
    if (stopConfirm) AlertDialog(onDismissRequest = { stopConfirm = false }, icon = { Icon(Icons.Default.Warning, null) },
        title = { Text("Stop the whole swarm?") },
        text = { Text("Every agent stops now. What the run already spent stays spent; the board and history stay here.") },
        confirmButton = { TextButton(onClick = { stopConfirm = false; vm.stop() }) { Text("Stop run", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = { stopConfirm = false }) { Text("Cancel") } })
    if (snap != null && (selected != null || edge != null)) NodeInspectorSheet(snap, ui.replayEvents, selected, edge,
        readOnly = ui.replayIndex != null || !running, busy = busy, notice = notice, agent = agent,
        onAction = vm::interject, onDismiss = { selected = null; edge = null })
}

@Composable private fun statusColor(status: String) = when (status) {
    "RUNNING" -> MaterialTheme.colorScheme.primary
    "PAUSED" -> MaterialTheme.colorScheme.tertiary
    "COMPLETED" -> MaterialTheme.colorScheme.secondary
    "ERROR" -> MaterialTheme.colorScheme.error
    else -> MaterialTheme.colorScheme.outline
}
private fun statusLabel(status: String) = when (status) {
    "RUNNING" -> "Running"; "PAUSED" -> "Paused"; "COMPLETED" -> "Completed"; "ERROR" -> "Failed"; "STOPPED" -> "Stopped"
    else -> status.lowercase().replaceFirstChar { it.uppercase() }
}

@Composable private fun RunHeader(ui: SwarmUiState, live: SwarmSnapshot, running: Boolean, busy: Boolean, onPauseToggle: () -> Unit,
    onStop: () -> Unit, onNew: () -> Unit) {
    val run = live.run
    val fraction = if (run.maxBudget > 0) (run.spent / run.maxBudget).toFloat().coerceIn(0f, 1f) else 0f
    val progress by animateFloatAsState(fraction, label = "budget")
    val active = live.nodes.count { it.state.active }
    val ticks = ui.events.filter { it.eventType == EventType.COST_TICK && it.timestamp > 0 }
    val rate = ticks.firstOrNull()?.let { a -> ticks.lastOrNull()?.let { b ->
        val seconds = (b.timestamp - a.timestamp) / 1000.0
        val from = a.payload.long("totalTokens"); val to = b.payload.long("totalTokens")
        if (seconds > 1 && from != null && to != null && to >= from) "${((to - from) / seconds).toInt()} tok/s" else null
    } }
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(StudioHairlineWidth, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
                SwarmPill(statusLabel(run.status), statusColor(run.status), dot = true, pulse = run.status == "RUNNING")
                val connection = when { ui.connected -> "live"; running -> "reconnecting…"; else -> "offline" }
                Telemetry(connection, color = if (ui.connected) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.weight(1f))
                Telemetry("$active active")
            }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(usd(run.spent), style = MaterialTheme.typography.titleLarge)
                    Text("  of ${usdShort(run.maxBudget)}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f))
                    Telemetry(listOfNotNull("${compactTokens(run.totalTokens)} tok", rate).joinToString(" · "))
                }
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth(), drawStopIndicator = {},
                    color = when { fraction >= 1f -> MaterialTheme.colorScheme.error; fraction >= .8f -> MaterialTheme.colorScheme.tertiary
                        else -> MaterialTheme.colorScheme.primary })
            }
            if (running) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val paused = run.status == "PAUSED"
                FilledTonalButton(onClick = onPauseToggle, enabled = !busy && ui.replayIndex == null, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                    if (busy) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    else Icon(if (paused) Icons.Default.PlayArrow else PauseIcon, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp)); Text(if (paused) "Resume all" else "Pause all")
                }
                OutlinedButton(onClick = onStop, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    border = BorderStroke(StudioHairlineWidth * 1.5f, MaterialTheme.colorScheme.error.copy(alpha = .6f))) { Text("Stop") }
            } else if (run.status in terminal) Row(verticalAlignment = Alignment.CenterVertically) {
                Text(when (run.status) { "COMPLETED" -> "Finished. The board and history stay here."; "ERROR" -> "The run failed."
                    else -> "The run was stopped." }, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                Button(onClick = onNew, enabled = !busy) { Text("New swarm") }
            }
        }
    }
}

@Composable private fun HeroEmpty(configured: Boolean, busy: Boolean, onLaunch: () -> Unit, onSettings: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = 48.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.primaryContainer,
            border = BorderStroke(StudioHairlineWidth, MaterialTheme.colorScheme.primary.copy(alpha = .4f)), modifier = Modifier.size(64.dp)) {
            Box(contentAlignment = Alignment.Center) { Icon(com.example.openrouteragent.StudioSymbols.Network, null, tint = MaterialTheme.colorScheme.onPrimaryContainer) }
        }
        Text("Run a team of agents", style = MaterialTheme.typography.headlineSmall)
        Text(if (configured) "Describe a goal. A planner proposes a team from the library; you adjust it and launch. Agents can ask you questions as they work."
            else "Connect your swarm server first, then describe a goal and launch a team.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        if (configured) Button(onClick = onLaunch, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
            Icon(Icons.Default.Add, null); Spacer(Modifier.width(8.dp)); Text("New swarm")
        } else Button(onClick = onSettings, modifier = Modifier.heightIn(min = 48.dp)) { Text("Set up server") }
    }
}

@Composable private fun HeaderSkeleton() {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SkeletonBlock(Modifier.fillMaxWidth().height(120.dp)); SkeletonBlock(Modifier.fillMaxWidth().height(40.dp))
        SkeletonBlock(Modifier.fillMaxWidth().height(220.dp))
    }
}

@Composable private fun NoticeBanner(text: String) {
    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.errorContainer, contentColor = MaterialTheme.colorScheme.onErrorContainer,
        modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Assertive }) {
        Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(Icons.Default.Warning, null, Modifier.size(18.dp)); Text(text, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable private fun ReplayStrip(event: Long, onLive: () -> Unit) {
    Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.tertiaryContainer, contentColor = MaterialTheme.colorScheme.onTertiaryContainer) {
        Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Replaying · showing the swarm as of event $event", style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
            TextButton(onClick = onLive) { Text("Back to live") }
        }
    }
}
