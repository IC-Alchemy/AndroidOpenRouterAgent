package com.example.openrouteragent.ui.swarm

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.openrouteragent.AgentViewModel
import com.example.openrouteragent.data.swarm.*
import java.util.Locale

internal fun usd(v: Double) = String.format(Locale.US, "$%.3f", v)
internal fun nodeColor(state: NodeState) = when (state) {
    NodeState.THINKING -> Color(0xFF81A9FF)
    NodeState.TOOL_CALL -> Color(0xFFB9A0FF)
    NodeState.SUSPENDED, NodeState.WAITING_PEER -> Color(0xFFF0B65A)
    NodeState.WAITING_HUMAN -> Color(0xFF4AE9F5)
    NodeState.ERROR -> Color(0xFFFF7777)
    NodeState.DONE -> Color(0xFF63D6A1)
    else -> Color(0xFF84919F)
}
@Composable internal fun SwarmScreen(agent: AgentViewModel, onBack: () -> Unit, onSettings: () -> Unit,
    vm: SwarmViewModel = viewModel()) {
    val ui by vm.state.collectAsState()
    val busy by vm.busy.collectAsState()
    val notice by vm.notice.collectAsState()
    val draft by vm.draft.collectAsState()
    val owner = LocalContext.current as? LifecycleOwner
    DisposableEffect(owner, vm) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) vm.resume() }
        owner?.lifecycle?.addObserver(observer)
        if (owner == null) vm.resume()
        onDispose { owner?.lifecycle?.removeObserver(observer) }
    }
    var launch by remember { mutableStateOf(false) }
    var tab by remember { mutableIntStateOf(0) }
    var selected by remember { mutableStateOf<String?>(null) }
    var edge by remember { mutableStateOf<Pair<String,String>?>(null) }
    var stopConfirm by remember { mutableStateOf(false) }
    val live = ui.snapshot
    val snap = ui.visible
    val running = live?.run?.status in setOf("RUNNING","PAUSED")
    BackHandler(onBack = onBack)
    MaterialTheme(colorScheme = darkColorScheme(background = Color(0xFF080C12), surface = Color(0xFF111923),
        primary = Color(0xFF54D7E8), onSurface = Color(0xFFE1EAF4))) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = onBack) { Text("Back") }
                    Text("CLOUD SWARM", fontFamily = FontFamily.Monospace)
                    TextButton(onClick = onSettings) { Text("Server") }
                }
                if (live != null) {
                    val run = live.run
                    Text("${run.status}   /   ${if (ui.connected) "LIVE SSE" else if (running) "RECONNECTING" else "OFFLINE"}", fontFamily = FontFamily.Monospace)
                    LinearProgressIndicator(progress = { if (run.maxBudget > 0) (run.spent / run.maxBudget).toFloat().coerceIn(0f,1f) else 0f }, modifier = Modifier.fillMaxWidth())
                    Text("${usd(run.spent)} / ${usd(run.maxBudget)}   ·   ${run.totalTokens} tokens", fontFamily = FontFamily.Monospace)
                    val active = live.nodes.count { it.state !in setOf(NodeState.IDLE,NodeState.DONE,NodeState.ERROR) }
                    val ticks = ui.events.filter { it.eventType == EventType.COST_TICK && it.timestamp > 0 }
                    val first = ticks.firstOrNull(); val last = ticks.lastOrNull()
                    val elapsed = if (first != null && last != null) (last.timestamp - first.timestamp) / 1000.0 else 0.0
                    val throughput = if (elapsed > 0 && first != null && last != null) {
                        val a = first.payload.long("totalTokens"); val b = last.payload.long("totalTokens")
                        if (a != null && b != null && b >= a) "${((b-a)/elapsed).toInt()} tok/s" else "— tok/s"
                    } else "— tok/s"
                    Text("$active active · ${run.activeCoroutines ?: "—"} coroutines · $throughput", fontFamily = FontFamily.Monospace)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton(enabled = running && !busy && ui.replayIndex == null, onClick = {
                            vm.interject(SwarmInterject(if (run.status == "PAUSED") "RESUME_ALL" else "PAUSE_ALL"))
                        }) { Text(if (run.status == "PAUSED") "Resume" else "Pause all") }
                        TextButton(enabled = running && !busy, onClick = { stopConfirm = true }) { Text("Emergency stop", color = MaterialTheme.colorScheme.error) }
                        TextButton(enabled = !running && !busy, onClick = { launch = true }) { Text(if (draft != null) "Review plan" else "New") }
                    }
                } else {
                    Button(enabled = !busy, onClick = { launch = true }) { Text(if (draft != null) "Review plan" else "Launch swarm") }
                    Text(if (draft != null) "A plan is waiting for your approval." else "Configure your server, then launch a test team.")
                }
                (notice ?: ui.error)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (snap != null) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        listOf("Topology","Timeline","Analytics").forEachIndexed { i, name ->
                            FilterChip(tab == i, { tab = i }, label = { Text(name) }, modifier = Modifier.weight(1f))
                        }
                    }
                    if (ui.replayIndex != null) Text("REPLAY · event ${snap.lastEventId}", color = Color(0xFFF0B65A))
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        when (tab) {
                            0 -> SwarmTopologyCanvas(snap, ui.replayEvents, ui.replayIndex == null, { selected = it }, { edge = it })
                            1 -> SwarmTimelineView(ui, vm::replay)
                            2 -> SwarmAnalyticsView(snap)
                        }
                    }
                }
            }
        }
        if (launch) SwarmLauncherSheet(agent, busy, notice, draft, onDismiss = { launch = false },
            onPropose = { vm.propose(it, agent.config.apiKey) }, onDiscardDraft = vm::discardDraft) { spec, approved ->
            launch = false; vm.launch(spec, agent.config.apiKey, approved)
        }
        if (stopConfirm) AlertDialog(onDismissRequest = { stopConfirm = false }, title = { Text("Stop the entire swarm?") },
            text = { Text("Requests cancellation on the server. Already incurred costs remain.") },
            confirmButton = { TextButton(onClick = { stopConfirm = false; vm.stop() }) { Text("Stop run") } },
            dismissButton = { TextButton(onClick = { stopConfirm = false }) { Text("Cancel") } })
        if (snap != null && (selected != null || edge != null)) NodeInspectorSheet(snap, ui.replayEvents, selected, edge,
            readOnly = ui.replayIndex != null || !running || busy, agent = agent,
            onAction = vm::interject, onDismiss = { selected = null; edge = null })
    }
}
