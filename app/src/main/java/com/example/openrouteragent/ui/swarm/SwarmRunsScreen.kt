package com.example.openrouteragent.ui.swarm

import android.app.Application
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.openrouteragent.StudioHairlineWidth
import com.example.openrouteragent.data.swarm.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

// The Runs library (docs/superpowers/specs/2026-12-02-swarm-run-replay-design.md §4): runs still on the swarm server and replays saved on the
// phone. Each list loads on its own, so a server that is down never hides what is saved here.

/** Where a replay comes from: the swarm server (which also has live runs) or a copy saved on the phone. */
internal sealed interface RunSource {
    val id: String
    data class Server(override val id: String) : RunSource
    data class Saved(override val id: String) : RunSource
}

internal sealed interface RunsSection {
    /** The request is in flight. */
    data object Loading : RunsSection
    /** No swarm server is saved, so there is nothing to ask. */
    data object NotConfigured : RunsSection
    data class Failed(val message: String) : RunsSection
    data class Ready(val items: List<RunListItem>) : RunsSection
}

/** "Dec 3, 2026 14:05": unambiguous, and the same wherever the run is listed. */
internal fun formatRunTime(epochMs: Long, zone: ZoneId = ZoneId.systemDefault(), locale: Locale = Locale.getDefault()): String =
    DateTimeFormatter.ofPattern("MMM d, yyyy HH:mm", locale).withZone(zone).format(Instant.ofEpochMilli(epochMs))

internal fun agentsLabel(count: Int) = if (count == 1) "1 agent" else "$count agents"

/** Why a list could not be loaded, with the next step. */
internal fun runsFailureText(e: Throwable): String = when {
    e is SwarmHttpException && (e.code == 401 || e.code == 403) ->
        "The swarm server refused the dev secret (HTTP ${e.code}). Check it in Swarm settings, then try again."
    e is SwarmHttpException && (e.code == 404 || e.code == 405) ->
        "This swarm server can't list runs yet (HTTP ${e.code}). Update the server, then try again."
    e is SwarmHttpException -> "The swarm server couldn't list its runs (HTTP ${e.code}). Try again in a moment."
    e is SerializationException -> "The swarm server's reply wasn't in the format this app expects, so no replays can be listed. Try again, or update the server."
    e is IOException -> "Couldn't reach the swarm server. Check the connection, then try again."
    e is IllegalArgumentException -> "The swarm server settings aren't valid. Fix them in Swarm settings, then try again."
    else -> "Couldn't load the runs. Try again."
}

/**
 * The two lists. [fetchServer] returns null when no server is set up. [Loading][RunsSection.Loading] is a state only while a request is
 * really in flight; every failure ends as [RunsSection.Failed] with a reason.
 */
internal class RunsLibrary(private val fetchServer: suspend () -> List<RunListItem>?, private val readSaved: () -> List<RunListItem>,
    private val io: CoroutineDispatcher = Dispatchers.IO) {
    private val _server = MutableStateFlow<RunsSection>(RunsSection.Loading)
    val server: StateFlow<RunsSection> = _server.asStateFlow()
    private val _saved = MutableStateFlow<RunsSection>(RunsSection.Loading)
    val saved: StateFlow<RunsSection> = _saved.asStateFlow()

    suspend fun loadServer() {
        _server.value = RunsSection.Loading
        _server.value = try { fetchServer()?.let { RunsSection.Ready(it) } ?: RunsSection.NotConfigured }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { RunsSection.Failed(runsFailureText(e)) }
    }

    /** Saved replays are on this phone, so a re-read keeps the rows on screen until the new list is ready. */
    suspend fun loadSaved() {
        _saved.value = try { RunsSection.Ready(withContext(io) { readSaved() }) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { RunsSection.Failed("Couldn't read the replays saved on this phone. Try again.") }
    }

    suspend fun loadAll() = coroutineScope { launch { loadSaved() }; launch { loadServer() } }
}

internal class RunsViewModel(application: Application) : AndroidViewModel(application) {
    private val app: Application get() = getApplication()
    private val library = RunsLibrary(
        fetchServer = {
            val server = withContext(Dispatchers.IO) { SwarmSession.storageFactory(app).loadSwarmServer() }
            if (server.baseUrl.isBlank() || server.secret.isBlank()) null else SwarmSession.client(server).runs()
        },
        readSaved = { ReplayStore(replayStoreDir(app)).list() })
    val server = library.server
    val saved = library.saved
    private var serverJob: Job? = null
    private var savedJob: Job? = null

    init { reload() }

    /** Asks the server again and re-reads the saved replays. */
    fun reload() {
        loadServer()
        loadSaved()
    }

    fun loadServer() {
        if (serverJob?.isActive == true) return
        serverJob = viewModelScope.launch { library.loadServer() }
    }

    /** A replay may have been saved while the viewer was open. */
    fun loadSaved() {
        if (savedJob?.isActive == true) return
        savedJob = viewModelScope.launch { library.loadSaved() }
    }
}

@Composable internal fun SwarmRunsScreen(onOpen: (RunSource) -> Unit, onBack: () -> Unit, vm: RunsViewModel = viewModel()) {
    val server by vm.server.collectAsState()
    val saved by vm.saved.collectAsState()
    val owner = LocalContext.current as? LifecycleOwner
    DisposableEffect(owner, vm) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) vm.loadSaved() }
        owner?.lifecycle?.addObserver(observer)
        onDispose { owner?.lifecycle?.removeObserver(observer) }
    }
    BackHandler(onBack = onBack)
    SwarmRunsContent(server, saved, onOpen, onRetry = vm::reload, onRefresh = vm::reload, onBack = onBack)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun SwarmRunsContent(server: RunsSection, saved: RunsSection, onOpen: (RunSource) -> Unit, onRetry: () -> Unit,
    onRefresh: () -> Unit, onBack: () -> Unit, zone: ZoneId = ZoneId.systemDefault(), locale: Locale = Locale.getDefault()) {
    val nothingAnywhere = (server as? RunsSection.Ready)?.items?.isEmpty() == true && (saved as? RunsSection.Ready)?.items?.isEmpty() == true
    Scaffold(topBar = {
        TopAppBar(expandedHeight = 56.dp, title = { Text("Runs", style = MaterialTheme.typography.titleMedium) },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            actions = { IconButton(onClick = onRefresh, enabled = server !is RunsSection.Loading) { Icon(Icons.Default.Refresh, "Refresh runs") } })
    }) { padding ->
        if (nothingAnywhere) SwarmEmptyState("No runs yet", "Runs you start show up here. Open one and choose Save offline to keep a copy on this phone.",
            Modifier.padding(padding))
        else LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item { SwarmSectionHeader("On server") }
            section(server, saved = false, loadingText = "Loading runs from the server", emptyText = "No runs on the server yet.",
                notConfiguredText = "Connect your swarm server in Swarm settings to see its runs here.", onOpen, onRetry, zone, locale)
            item { SwarmSectionHeader("Saved on phone") }
            section(saved, saved = true, loadingText = "Loading saved replays", emptyText = "Nothing saved on this phone yet. Open a run and choose Save offline.",
                notConfiguredText = "", onOpen, onRetry, zone, locale)
        }
    }
}

private fun LazyListScope.section(state: RunsSection, saved: Boolean, loadingText: String, emptyText: String, notConfiguredText: String,
    onOpen: (RunSource) -> Unit, onRetry: () -> Unit, zone: ZoneId, locale: Locale) {
    when (state) {
        RunsSection.Loading -> item {
            // Placeholders show only while the request is really in flight.
            Column(Modifier.fillMaxWidth().semantics { contentDescription = loadingText }, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                repeat(3) { SkeletonBlock(Modifier.fillMaxWidth().height(76.dp)) }
            }
        }
        RunsSection.NotConfigured -> item { SectionNote(notConfiguredText) }
        is RunsSection.Failed -> item { FailedNote(state.message, onRetry) }
        is RunsSection.Ready -> if (state.items.isEmpty()) item { SectionNote(emptyText) }
            else items(state.items, key = { (if (saved) "saved-" else "server-") + it.id }) { run ->
                RunRow(run, saved, { onOpen(if (saved) RunSource.Saved(run.id) else RunSource.Server(run.id)) }, zone, locale)
            }
    }
}

@Composable private fun SectionNote(text: String) =
    Text(text, Modifier.fillMaxWidth().padding(vertical = 8.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable private fun FailedNote(message: String, onRetry: () -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(message, style = MaterialTheme.typography.bodyMedium)
            FilledTonalButton(onClick = onRetry, modifier = Modifier.heightIn(min = 48.dp)) { Text("Retry") }
        }
    }
}

/**
 * One run: goal (two lines), status chip, date, spend, agents. A replay saved while its run was still going keeps the status it had then,
 * so it is shown as unfinished and dated "as of" its last update, never as running now.
 */
@Composable private fun RunRow(run: RunListItem, saved: Boolean, onClick: () -> Unit, zone: ZoneId, locale: Locale) {
    val unfinished = saved && run.status in setOf("RUNNING", "PAUSED")
    val color = if (unfinished) MaterialTheme.colorScheme.tertiary else statusColor(run.status)
    val label = if (unfinished) "Unfinished" else statusLabel(run.status)
    val when_ = if (unfinished) "as of ${formatRunTime(run.updatedAt, zone, locale)}" else formatRunTime(run.createdAt, zone, locale)
    Surface(onClick = onClick, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow, border = BorderStroke(StudioHairlineWidth, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(run.goal.ifBlank { "Untitled run" }, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            // A static dot: the list was read at one moment, so nothing here claims to be live.
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SwarmPill(label, color, dot = true)
                Text("$when_ · ${usd(run.spent)} · ${agentsLabel(run.agents)}", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
