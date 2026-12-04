package com.example.openrouteragent.ui.swarm

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.openrouteragent.StudioHairlineWidth
import com.example.openrouteragent.data.swarm.*
import kotlinx.coroutines.delay

internal enum class FeedKind { Hire, Message, Board, Question, Tool, Turn, Run }
/** One readable line of the run's history. [index] is the event's position in the full event list. */
internal data class FeedItem(val index: Int, val time: Long, val kind: FeedKind, val actor: String?, val title: String, val detail: String? = null,
    val failed: Boolean = false)

private enum class FeedFilter(val label: String, val kinds: Set<FeedKind>) {
    Highlights("Highlights", setOf(FeedKind.Hire, FeedKind.Message, FeedKind.Board, FeedKind.Question, FeedKind.Run)),
    Messages("Messages", setOf(FeedKind.Message)),
    Board("Board", setOf(FeedKind.Board)),
    Questions("Questions", setOf(FeedKind.Question)),
    Everything("Everything", FeedKind.entries.toSet()),
}

/** The event log as sentences: who did what, in order. Streaming text and cost ticks are left to the inspector. */
internal fun feedItems(events: List<SwarmEvent>, names: Map<String, String>): List<FeedItem> {
    val known = names.toMutableMap()
    fun who(id: String?) = when (id) { null -> "Someone"; "HUMAN" -> "You"; "*" -> "everyone"; else -> known[id] ?: "An agent" }
    return events.mapIndexedNotNull { i, e ->
        val p = e.payload
        when (e.eventType) {
            EventType.SPAWN -> {
                val node = p.read<SwarmNode>("node")
                val id = node?.id ?: e.nodeId ?: return@mapIndexedNotNull null
                val name = node?.name ?: p.str("name") ?: id
                known[id] = name
                val parent = node?.parentId ?: p.str("parentId")
                when {
                    node?.kind == NodeKind.OR_SUBAGENT || node?.kind == NodeKind.OR_ADVISOR ->
                        FeedItem(i, e.timestamp, FeedKind.Tool, parent, "${who(parent)} started worker $name")
                    parent != null -> FeedItem(i, e.timestamp, FeedKind.Hire, parent, "${who(parent)} hired $name", node?.model)
                    else -> FeedItem(i, e.timestamp, FeedKind.Hire, id, "$name joined", node?.model)
                }
            }
            EventType.MSG_SENT -> {
                val m = p.read<AgentMessage>("message") ?: return@mapIndexedNotNull null
                FeedItem(i, e.timestamp, FeedKind.Message, m.from, "${who(m.from)} → ${who(m.to)}" + if (m.subject.isNotBlank()) " · ${m.subject}" else "",
                    m.text.take(160))
            }
            EventType.BLACKBOARD_UPDATE -> {
                val item = p.read<BlackboardItem>("item") ?: return@mapIndexedNotNull null
                val owner = item.ownerNodeId ?: e.nodeId
                if (item.kind == "TASK") FeedItem(i, e.timestamp, FeedKind.Board, owner, "${who(owner)} · task ${item.title}", item.status?.lowercase())
                else FeedItem(i, e.timestamp, FeedKind.Board, owner, "${who(owner)} wrote ${item.title}", if (item.version > 1) "version ${item.version}" else null)
            }
            EventType.HUMAN_INPUT_REQUIRED -> FeedItem(i, e.timestamp, FeedKind.Question, e.nodeId,
                "${who(e.nodeId)} asked you" + (p.str("urgency")?.let { " · $it" } ?: ""), p.str("question"))
            EventType.HUMAN_INPUT_EXPIRED -> FeedItem(i, e.timestamp, FeedKind.Question, e.nodeId, "${who(e.nodeId)} went ahead",
                p.str("assumption")?.let { "with: $it" })
            EventType.HUMAN_INPUT_ANSWERED -> FeedItem(i, e.timestamp, FeedKind.Question, e.nodeId,
                if (p.str("cancelled") == "true") "${who(e.nodeId)}'s question was withdrawn"
                else "You answered ${who(e.nodeId)}" + if (p.str("late") == "true") " · late" else "")
            EventType.TOOL_START -> {
                val name = p.str("name") ?: return@mapIndexedNotNull null
                if (name == "openrouter:responses") FeedItem(i, e.timestamp, FeedKind.Turn, e.nodeId, "${who(e.nodeId)} · turn ${p.str("turn") ?: ""}".trim(),
                    p.str("modelId"))
                else FeedItem(i, e.timestamp, FeedKind.Tool, e.nodeId, "${who(e.nodeId)} · ${swarmToolName(name)}", swarmToolDetail(name, p.str("args")))
            }
            EventType.TOOL_END -> if (p.str("success") == "false" || p.str("status") == "ERROR")
                FeedItem(i, e.timestamp, FeedKind.Tool, e.nodeId, "${who(e.nodeId)} · ${swarmToolName(p.str("name").orEmpty())} failed",
                    p.str("error")?.replace('_', ' '), failed = true) else null
            EventType.STATE_CHANGE -> when {
                p.str("runStatus") != null -> FeedItem(i, e.timestamp, FeedKind.Run, null,
                    if (p.str("runStatus") == "PAUSED") "Swarm paused" else "Swarm resumed")
                p.str("model") != null -> FeedItem(i, e.timestamp, FeedKind.Run, e.nodeId, "${who(e.nodeId)} now uses ${p.str("model")}")
                else -> null
            }
            EventType.RETRYING -> FeedItem(i, e.timestamp, FeedKind.Run, e.nodeId,
                "${who(e.nodeId)} · ${if (p.long("status") == 429L) "rate limited" else "provider error"}, retry ${p.str("attempt") ?: ""} in ${((p.long("waitMs") ?: 0) + 999) / 1000}s".trim(),
                p.str("reason")?.replace('_', ' '), failed = true)
            EventType.MODEL_FALLBACK -> FeedItem(i, e.timestamp, FeedKind.Run, e.nodeId, "${who(e.nodeId)} · answered by backup ${p.str("used")}",
                "instead of ${p.str("requested")}")
            EventType.RUN_RESUMED -> FeedItem(i, e.timestamp, FeedKind.Run, null, "You continued the run",
                listOfNotNull(p.str("reason")?.let { "after: ${plainReason(it)}" }, p.num("maxBudget")?.let { "budget ${usdShort(it)}" }).joinToString(" · ").ifBlank { null })
            EventType.FILE_WRITTEN -> FeedItem(i, e.timestamp, FeedKind.Board, e.nodeId, "${who(e.nodeId)} wrote result file ${p.str("path").orEmpty()}".trim(),
                (p.long("version") ?: 1L).takeIf { it > 1 }?.let { "version $it" })
            EventType.RUN_COMPLETE, EventType.RUN_ERROR -> FeedItem(i, e.timestamp, FeedKind.Run, null,
                "Run ${(p.str("status") ?: if (e.eventType == EventType.RUN_ERROR) "failed" else "completed").lowercase()}",
                listOfNotNull(p.str("reason")?.let(::plainReason), p.num("spentUsd")?.let(::usd)).joinToString(" · ").ifBlank { null },
                failed = e.eventType == EventType.RUN_ERROR)
            else -> null
        }
    }
}

internal fun elapsed(ms: Long): String { val s = (ms / 1000).coerceAtLeast(0); return "%d:%02d".format(s / 60, s % 60) }

@Composable private fun feedColor(item: FeedItem): Color = with(MaterialTheme.colorScheme) {
    if (item.failed) return error
    when (item.kind) {
        FeedKind.Hire -> secondary; FeedKind.Message -> primary; FeedKind.Board -> secondary
        FeedKind.Question -> tertiary; FeedKind.Run -> onSurface; else -> outline
    }
}

/** History as a readable feed with a replay scrubber. Tapping a line rewinds the whole screen to that moment. */
@Composable internal fun SwarmTimelineView(ui: SwarmUiState, onReplay: (Int?) -> Unit) {
    val all = ui.events
    val names = ui.snapshot?.nodes.orEmpty().associate { it.id to it.name }
    val feed = remember(all.size, names.size) { feedItems(all, names) }
    var filter by rememberSaveable { mutableStateOf(FeedFilter.Highlights) }
    val shown = remember(feed, filter) { feed.filter { it.kind in filter.kinds } }
    val start = all.firstOrNull()?.timestamp ?: 0L
    val position = ui.replayIndex ?: all.size
    // History is "loading" only while the stream is connected; otherwise say it isn't coming yet.
    val missingHistory = all.isEmpty() && (ui.snapshot?.lastEventId ?: 0) > 0
    val loadingHistory = missingHistory && ui.connected
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FeedFilter.entries.forEach { f -> FilterChip(filter == f, { filter = f }, label = { Text(f.label) }) }
        }
        val list = rememberLazyListState()
        LaunchedEffect(shown.size, ui.replayIndex == null) { if (ui.replayIndex == null && shown.isNotEmpty()) list.animateScrollToItem(shown.lastIndex) }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                loadingHistory -> Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    repeat(6) { Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        SkeletonBlock(Modifier.size(36.dp, 12.dp)); SkeletonBlock(Modifier.fillMaxWidth(.6f + (it % 3) * .1f).height(12.dp)) } }
                }
                missingHistory -> SwarmEmptyState("History not loaded", ui.error ?: "Not connected to the swarm server; history loads once it is.")
                shown.isEmpty() -> SwarmEmptyState(if (all.isEmpty()) "No history yet" else "Nothing here",
                    if (all.isEmpty()) "Events appear as the swarm works." else "No ${filter.label.lowercase()} in this run yet.")
                else -> LazyColumn(state = list, contentPadding = PaddingValues(vertical = 4.dp)) {
                    itemsIndexed(shown, key = { _, it -> it.index }) { i, item ->
                        FeedRow(item, start, first = i == 0, last = i == shown.lastIndex, future = item.index >= position,
                            onClick = { onReplay(item.index + 1) })
                    }
                }
            }
        }
        if (all.isNotEmpty()) ReplayBar(all, position, start, ui.replayIndex != null, ui.connected, onReplay)
    }
}

@Composable private fun FeedRow(item: FeedItem, start: Long, first: Boolean, last: Boolean, future: Boolean, onClick: () -> Unit) {
    val color = feedColor(item)
    val rail = MaterialTheme.colorScheme.outlineVariant
    Row(Modifier.fillMaxWidth().alpha(if (future) .38f else 1f).clickable(role = Role.Button, onClickLabel = "Replay to here", onClick = onClick)
        .heightIn(min = 48.dp).padding(horizontal = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Telemetry(elapsed(item.time - start), Modifier.width(44.dp).padding(top = 12.dp))
        Column(Modifier.width(12.dp).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.width(StudioHairlineWidth * 2).height(14.dp).background(if (first) Color.Transparent else rail))
            Box(Modifier.size(8.dp).clip(CircleShape).background(color))
            Box(Modifier.width(StudioHairlineWidth * 2).weight(1f).background(if (last) Color.Transparent else rail))
        }
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
            Text(item.title, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis,
                color = if (item.failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
            item.detail?.takeIf { it.isNotBlank() }?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2,
                    overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** Scrub or play the run back; the canvas, stats and inspector all follow the replay position. */
@Composable private fun ReplayBar(all: List<SwarmEvent>, position: Int, start: Long, replaying: Boolean, connected: Boolean, onReplay: (Int?) -> Unit) {
    var playing by remember { mutableStateOf(false) }
    val current by rememberUpdatedState(position)
    LaunchedEffect(playing) {
        if (!playing) return@LaunchedEffect
        var i = if (current >= all.size) 0 else current
        while (playing && i < all.size) {
            // Skip streaming text chunks so each step is something a person can see happen.
            do { i++ } while (i < all.size && all[i - 1].eventType in setOf(EventType.TOKEN_DELTA, EventType.COST_TICK))
            onReplay(i); delay(260)
        }
        playing = false; onReplay(null)
    }
    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = androidx.compose.foundation.BorderStroke(StudioHairlineWidth, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                IconButton(onClick = { playing = !playing }) {
                    Icon(if (playing) PauseIcon else Icons.Default.PlayArrow, if (playing) "Pause replay" else "Play replay")
                }
                Column(Modifier.weight(1f)) {
                    Text(when { replaying -> "Replay"; connected -> "Live"; else -> "Latest received" }, style = MaterialTheme.typography.labelLarge,
                        color = when { replaying -> MaterialTheme.colorScheme.tertiary; connected -> MaterialTheme.colorScheme.secondary
                            else -> MaterialTheme.colorScheme.onSurfaceVariant })
                    Telemetry("${elapsed((all.getOrNull(position - 1)?.timestamp ?: start) - start)} / ${elapsed(all.last().timestamp - start)} · event $position of ${all.size}")
                }
                if (replaying) FilledTonalButton(onClick = { playing = false; onReplay(null) }) { Text("Back to live") }
            }
            Slider(value = position.toFloat(), onValueChange = { playing = false; onReplay(it.toInt().coerceIn(0, all.size)) },
                valueRange = 0f..all.size.toFloat())
        }
    }
}
