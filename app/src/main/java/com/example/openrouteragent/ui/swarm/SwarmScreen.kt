package com.example.openrouteragent.ui.swarm

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import kotlinx.coroutines.launch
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.openrouteragent.AgentViewModel
import com.example.openrouteragent.MiniAppActivity
import com.example.openrouteragent.StudioHairlineWidth
import com.example.openrouteragent.data.swarm.*

private val tabs = listOf("Team", "Timeline", "Stats")

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun SwarmScreen(agent: AgentViewModel, onBack: () -> Unit, onSettings: () -> Unit, serverSaves: Int = 0,
    vm: SwarmViewModel = viewModel()) {
    val ui by vm.state.collectAsState()
    val busy by vm.busy.collectAsState()
    val notice by vm.notice.collectAsState()
    val configured by vm.configured.collectAsState()
    // A proposal the server wrote and the user hasn't approved yet; the launcher reopens on it.
    val draft by vm.draft.collectAsState()
    val review by vm.review.collectAsState()
    val result by vm.result.collectAsState()
    val resultWork by vm.resultWork.collectAsState()
    val resultNotice by vm.resultNotice.collectAsState()
    val resultMiniApps by vm.resultMiniApps.collectAsState()
    val owner = LocalContext.current as? LifecycleOwner
    DisposableEffect(owner, vm) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) vm.resume() }
        owner?.lifecycle?.addObserver(observer)
        if (owner == null) vm.resume()
        onDispose { owner?.lifecycle?.removeObserver(observer) }
    }
    // Settings is a sheet over this screen, so closing it is no ON_RESUME: reread the server after each save.
    LaunchedEffect(serverSaves) { if (serverSaves > 0) vm.resume() }
    var launch by remember { mutableStateOf(false) }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var selected by remember { mutableStateOf<String?>(null) }
    var edge by remember { mutableStateOf<Pair<String, String>?>(null) }
    var stopConfirm by remember { mutableStateOf(false) }
    var finishConfirm by remember { mutableStateOf(false) }
    var resuming by remember { mutableStateOf(false) }
    // The Runs library replaces the screen; a replay opens in its own activity.
    var showRuns by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    fun openReplay(source: RunSource, export: Boolean = false) = context.startActivity(ReplayActivity.intent(context, source, export))
    val live = ui.snapshot
    val snap = ui.visible
    val running = live?.run?.status in setOf("RUNNING", "PAUSED")
    val scope = rememberCoroutineScope()
    val saveResult = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(result.result?.download?.mime ?: "application/octet-stream")) { uri ->
        if (uri != null) vm.saveResultTo(uri) }
    val resultActions = remember(vm, context, saveResult) {
        ResultActions(onOpen = { path -> scope.launch { vm.prepareResult(path)?.let { openResultCopy(context, it) { msg -> vm.resultNotice(msg) } } } },
            onShare = { path -> scope.launch { vm.prepareResult(path)?.let { shareResultCopy(context, it) { msg -> vm.resultNotice(msg) } } } },
            onSave = { vm.result.value.result?.download?.filename?.let { name ->
                try { saveResult.launch(name) } catch (_: ActivityNotFoundException) { vm.resultNotice("No file manager on this phone can save a file. Use Share instead.") } } },
            onRetry = { vm.refreshResult() }, onDismissNotice = { vm.resultNotice(null) },
            onAddMiniApp = { scope.launch { vm.addResultMiniApp()?.let { app ->
                try { MiniAppActivity.open(context, app) } catch (_: ActivityNotFoundException) { vm.resultNotice("Added ${app.name}. Open it from Mini apps.") } } } })
    }
    BackHandler(enabled = !showRuns, onBack = onBack)
    // Questions reach the phone as notifications, so ask for the permission once a run is live.
    com.example.openrouteragent.NotificationPermissionPrompt(running)
    if (showRuns) SwarmRunsScreen(onOpen = { openReplay(it) }, onBack = { showRuns = false })
    else Scaffold(topBar = {
        // Compact bar: the run's own status lives in the dense row below, so the toolbar stays at 56 dp.
        TopAppBar(expandedHeight = 56.dp, title = {
            Column {
                Text("Swarm", style = MaterialTheme.typography.titleMedium)
                live?.run?.goal?.takeIf { it.isNotBlank() }?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
                        overflow = TextOverflow.Ellipsis)
                }
            }
        }, navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            actions = {
                if (running) TextButton(onClick = { finishConfirm = true }, enabled = !busy && ui.replayIndex == null) { Text("Finish now") }
                if (live != null && !running) IconButton(onClick = { launch = true }, enabled = !busy) { Icon(Icons.Default.Add, if (draft != null) "Review plan" else "New swarm") }
                IconButton(onClick = onSettings) { Icon(Icons.Default.Settings, "Swarm settings") }
                SwarmReplayEntries(hasRun = live != null, onRuns = { showRuns = true },
                    onExport = { live?.let { openReplay(RunSource.Server(it.run.id), export = true) } })
            })
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            notice?.let { NoticeBanner(it) }
            when {
                live == null && busy && configured == null -> HeaderSkeleton()
                live == null -> HeroEmpty(configured != false, busy, planning = review == PlanReview.Planning, reviewPending = draft != null,
                    onLaunch = { launch = true }, onSettings = onSettings)
                else -> RunBar(ui, live, running, busy, onPauseToggle = {
                    vm.interject(SwarmInterject(if (live.run.status == "PAUSED") "RESUME_ALL" else "PAUSE_ALL"))
                }, onStop = { stopConfirm = true }, onNew = { launch = true }, onContinue = { resuming = true },
                    reviewPending = draft != null)
            }
            // The run's end result sits above everything else once there is one, so nobody has to dig for it.
            if (live != null && ui.replayIndex == null && showResultCard(result, ui.ended))
                SwarmResultCard(result, ui.ended, resultWork, resultNotice, resultActions,
                    miniAppAdded = result.result?.let { miniAppKey(it) in resultMiniApps } == true,
                    canContinue = live.run.resumable)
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
                            0 -> SwarmTopologyCanvas(snap, ui.replayEvents, ui.replayIndex == null, { selected = it; edge = null }, { edge = it; selected = null },
                                connected = ui.connected)
                            1 -> SwarmTimelineView(ui, vm::replay)
                            else -> SwarmAnalyticsView(snap)
                        }
                    }
                }
            }
        }
    }
    if (launch) SwarmLauncherSheet(agent, vm, { launch = false }) { spec, approved -> launch = false; vm.launch(spec, SwarmProvider.forConfig(agent.config), approved) }
    live?.run?.let { run -> if (resuming) ContinueSheet(agent, run, busy, onDismiss = { resuming = false }) {
        vm.continueRun(it, SwarmProvider.forConfig(agent.config)) { resuming = false } } }
    if (finishConfirm) AlertDialog(onDismissRequest = { finishConfirm = false },
        title = { Text("Finish with current work?") },
        text = { Text("Stop new research, review and delegation. The server will assemble the current work using the remaining budget, or save the available artifacts if it cannot afford another request. An in-flight request may finish first.") },
        confirmButton = { TextButton(onClick = { finishConfirm = false; vm.interject(SwarmInterject("FINALIZE_ALL")) }) { Text("Finish now") } },
        dismissButton = { TextButton(onClick = { finishConfirm = false }) { Text("Keep working") } })
    if (stopConfirm) AlertDialog(onDismissRequest = { stopConfirm = false }, icon = { Icon(Icons.Default.Warning, null) },
        title = { Text("Stop the whole swarm?") },
        text = { Text("Every agent stops now. What the run already spent stays spent; the board and history stay here.") },
        confirmButton = { TextButton(onClick = { stopConfirm = false; vm.stop() }) { Text("Stop run", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = { stopConfirm = false }) { Text("Cancel") } })
    if (snap != null && (selected != null || edge != null)) NodeInspectorSheet(snap, ui.replayEvents, selected, edge,
        readOnly = ui.replayIndex != null || !running, busy = busy, notice = notice,
        onAction = vm::interject, onDismiss = { selected = null; edge = null }, connected = ui.connected)
}

private fun resultUri(context: Context, copy: SwarmResultCopy) = FileProvider.getUriForFile(context, context.packageName + ".files", copy.file)

/** Opens a result file in an app that views its type; a text type no app claims (Markdown, CSV) tries plain text before giving up. */
internal fun openResultCopy(context: Context, copy: SwarmResultCopy, report: (String) -> Unit) {
    val uri = try { resultUri(context, copy) } catch (_: IllegalArgumentException) { report("Couldn't open ${copy.name}."); return }
    val types = listOf(copy.mime) + if (copy.mime.startsWith("text/") && copy.mime != "text/plain") listOf("text/plain") else emptyList()
    for (type in types) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .apply { clipData = ClipData.newRawUri(copy.name, uri) })
            return
        } catch (_: ActivityNotFoundException) { }
    }
    report("No app on this phone opens ${copy.name}. Use Share or Save instead.")
}

internal fun shareResultCopy(context: Context, copy: SwarmResultCopy, report: (String) -> Unit) {
    val uri = try { resultUri(context, copy) } catch (_: IllegalArgumentException) { report("Couldn't share ${copy.name}."); return }
    val send = Intent(Intent.ACTION_SEND).setType(copy.mime).putExtra(Intent.EXTRA_STREAM, uri).putExtra(Intent.EXTRA_SUBJECT, copy.name)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).apply { clipData = ClipData.newRawUri(copy.name, uri) }
    try { context.startActivity(Intent.createChooser(send, "Share ${copy.name}").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
    catch (_: ActivityNotFoundException) { report("No app on this phone can receive the file. Use Save instead.") }
}

/**
 * The top-bar entries for replays: the Runs library, and an overflow menu whose "Export replay" opens the attached run (live or finished)
 * in the viewer with Save and Share offered at once. Without an attached run there is nothing to export, so the item is off.
 */
@Composable internal fun SwarmReplayEntries(hasRun: Boolean, onRuns: () -> Unit, onExport: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    IconButton(onClick = onRuns) { Icon(HistoryIcon, "Runs") }
    Box {
        IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "More options") }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(text = { Text("Export replay") }, enabled = hasRun, onClick = { menu = false; onExport() })
        }
    }
}

@Composable internal fun statusColor(status: String) = when (status) {
    "RUNNING" -> MaterialTheme.colorScheme.primary
    "PAUSED" -> MaterialTheme.colorScheme.tertiary
    "COMPLETED" -> MaterialTheme.colorScheme.secondary
    "ERROR" -> MaterialTheme.colorScheme.error
    else -> MaterialTheme.colorScheme.outline
}
internal fun statusLabel(status: String) = when (status) {
    "RUNNING" -> "Running"; "PAUSED" -> "Paused"; "COMPLETED" -> "Completed"; "ERROR" -> "Failed"; "STOPPED" -> "Stopped"
    else -> status.lowercase().replaceFirstChar { it.uppercase() }
}

/**
 * The run in one dense row (about 56 dp): status, spend against budget, and icon controls, with a thin budget bar under it.
 * Once the run has ended, the row says why in plain words and offers Continue when the server saved enough to resume it.
 */
@Composable internal fun RunBar(ui: SwarmUiState, live: SwarmSnapshot, running: Boolean, busy: Boolean, onPauseToggle: () -> Unit,
    onStop: () -> Unit, onNew: () -> Unit, onContinue: () -> Unit = {}, reviewPending: Boolean = false) {
    val run = live.run
    val fraction = if (run.maxBudget > 0) (run.spent / run.maxBudget).toFloat().coerceIn(0f, 1f) else 0f
    val progress by animateFloatAsState(fraction, label = "budget")
    val active = live.nodes.count { it.state.active }
    val retrying = live.nodes.count { it.retry != null }
    val connection = if (running && !ui.connected) "reconnecting…" else null
    val detail = if (running) listOfNotNull("$active working", retrying.takeIf { it > 0 }?.let { "$it waiting on the provider" }, connection).joinToString(" · ")
        else plainReason(run.reason, run.resumable) + if (!run.resumable) " This run can't be continued." else ""
    val color = statusColor(run.status)
    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(StudioHairlineWidth, MaterialTheme.colorScheme.outlineVariant), modifier = Modifier.testTag("swarm-run-bar")) {
        Column {
            Row(Modifier.fillMaxWidth().then(if (running) Modifier.height(56.dp) else Modifier.heightIn(min = 56.dp).padding(vertical = 4.dp))
                .padding(start = 12.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                // The dot pulses only while an agent is really working and the stream is live.
                Box(Modifier.semantics { contentDescription = "${statusLabel(run.status)}${if (ui.connected) ", live" else ""}"
                    liveRegion = LiveRegionMode.Polite }) { PulseDot(color, pulse = active > 0 && ui.connected && ui.replayIndex == null, size = 10.dp) }
                Column(Modifier.weight(1f)) {
                    Text(if (running) "${usdShort(run.spent)} / ${usdShort(run.maxBudget)}" else "${statusLabel(run.status)} · ${usdShort(run.spent)} / ${usdShort(run.maxBudget)}",
                        style = MaterialTheme.typography.titleSmall, maxLines = 1)
                    Text(detail, style = MaterialTheme.typography.bodySmall, maxLines = if (running) 1 else 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        color = if (connection != null || (!running && run.status == "ERROR")) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (running) {
                    val paused = run.status == "PAUSED"
                    FilledTonalIconButton(onClick = onPauseToggle, enabled = !busy && ui.replayIndex == null, modifier = Modifier.size(48.dp)) {
                        if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        else Icon(if (paused) Icons.Default.PlayArrow else PauseIcon, if (paused) "Resume all" else "Pause all")
                    }
                    IconButton(onClick = onStop, enabled = !busy, modifier = Modifier.size(48.dp),
                        colors = IconButtonDefaults.iconButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                        Icon(com.example.openrouteragent.StudioSymbols.Stop, "Stop swarm", Modifier.size(20.dp))
                    }
                } else if (run.resumable) FilledTonalButton(onClick = onContinue, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp).padding(end = 4.dp)) {
                    Icon(Icons.Default.PlayArrow, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Continue")
                } else FilledTonalButton(onClick = onNew, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp).padding(end = 4.dp)) {
                    Text(if (reviewPending) "Review plan" else "New swarm")
                }
            }
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().height(3.dp), drawStopIndicator = {}, gapSize = 0.dp,
                color = when { fraction >= 1f -> MaterialTheme.colorScheme.error; fraction >= .8f -> MaterialTheme.colorScheme.tertiary
                    else -> color }, trackColor = MaterialTheme.colorScheme.surfaceContainerHigh)
        }
    }
}

@Composable private fun HeroEmpty(configured: Boolean, busy: Boolean, planning: Boolean, reviewPending: Boolean, onLaunch: () -> Unit,
    onSettings: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = 48.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.primaryContainer,
            border = BorderStroke(StudioHairlineWidth, MaterialTheme.colorScheme.primary.copy(alpha = .4f)), modifier = Modifier.size(64.dp)) {
            Box(contentAlignment = Alignment.Center) { Icon(com.example.openrouteragent.StudioSymbols.Network, null, tint = MaterialTheme.colorScheme.onPrimaryContainer) }
        }
        Text("Run a team of agents", style = MaterialTheme.typography.headlineSmall)
        Text(when {
            !configured -> "Add your swarm dev secret in settings first, then describe a goal and launch a team."
            planning -> "The swarm server is writing a plan and choosing a team. Nothing runs yet."
            reviewPending -> "A plan is waiting for your approval. Nothing runs until you approve it."
            else -> "Describe a goal. The server writes a plan and picks a team; you review and adjust both, then approve. Agents can ask you questions as they work."
        },
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        // While planning the button stays live: it reopens the launcher, where the request's real state is shown.
        if (configured) Button(onClick = onLaunch, enabled = !busy || planning, modifier = Modifier.heightIn(min = 48.dp)) {
            if (planning) { CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary); Spacer(Modifier.width(8.dp)); Text("Planning…") }
            else if (reviewPending) Text("Review plan")
            else { Icon(Icons.Default.Add, null); Spacer(Modifier.width(8.dp)); Text("New swarm") }
        } else Button(onClick = onSettings, modifier = Modifier.heightIn(min = 48.dp)) { Text("Swarm settings") }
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
