package com.example.openrouteragent.ui.swarm

import androidx.compose.animation.core.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.openrouteragent.StudioHairlineWidth
import com.example.openrouteragent.data.swarm.*
import kotlin.math.*

private const val boardId = "@blackboard"

private fun graphPoints(nodes: List<SwarmNode>, size: Size): Map<String, Offset> {
    val center = Offset(size.width / 2, size.height / 2)
    val radius = min(size.width, size.height) * .3f
    val peers = nodes.filter { it.kind == NodeKind.LOCAL_AGENT }.sortedBy { it.id }
    val result = linkedMapOf(boardId to center)
    fun polar(origin: Offset, r: Float, angle: Double) = origin + Offset((cos(angle) * r).toFloat(), (sin(angle) * r).toFloat())
    peers.forEachIndexed { i, node -> result[node.id] = polar(center, radius, -PI / 2 + 2 * PI * i / peers.size) }
    nodes.filter { it.kind != NodeKind.LOCAL_AGENT }.groupBy { it.parentId }.forEach { (parent, children) ->
        val origin = result[parent] ?: center
        val angle = atan2((origin.y - center.y).toDouble(), (origin.x - center.x).toDouble())
        children.sortedBy { it.id }.forEachIndexed { i, node -> result[node.id] = polar(origin, radius * .5f, angle + (i - (children.size - 1) / 2.0) * .8) }
    }
    return result
}
private fun curve(a: Offset, b: Offset): Offset = (a + b) / 2f + Offset(-(b.y - a.y), (b.x - a.x)) * .15f
private fun bezier(a: Offset, b: Offset, t: Float): Offset = a * (1 - t) * (1 - t) + curve(a, b) * 2f * (1 - t) * t + b * t * t
private fun initials(name: String) = name.split(' ', '_', '-').filter { it.isNotBlank() }.take(2).joinToString("") { it.take(1).uppercase() }.ifBlank { "?" }

/** The team: a live graph (who talks to whom, who is working) above a roster with one 48 dp row per agent. */
/**
 * The one event the graph may animate: the newest message, hire or board write that arrived live after the graph appeared
 * (not history loaded or replayed later), happened in the last few seconds, and only while the stream is connected.
 */
internal fun liveTraffic(events: List<SwarmEvent>, seenUpTo: Long, now: Long, connected: Boolean): SwarmEvent? {
    if (!connected) return null
    val e = events.lastOrNull { it.eventType in setOf(EventType.MSG_SENT, EventType.SPAWN, EventType.BLACKBOARD_UPDATE) } ?: return null
    return e.takeIf { it.eventId > seenUpTo && now - it.timestamp in -5_000..5_000 }
}

@Composable internal fun SwarmTopologyCanvas(snapshot: SwarmSnapshot, events: List<SwarmEvent>, live: Boolean,
    onNode: (String) -> Unit, onEdge: (Pair<String, String>) -> Unit, connected: Boolean = true) {
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (snapshot.nodes.isEmpty()) { SwarmEmptyState("Assembling the team", "Agents appear as the server starts them."); return }
        TeamGraph(snapshot, events, live && connected, onNode, onEdge, Modifier.weight(1f).fillMaxWidth())
        TeamRoster(snapshot, live && connected, onNode, Modifier.weight(1f).fillMaxWidth())
    }
}

@Composable private fun TeamGraph(snapshot: SwarmSnapshot, events: List<SwarmEvent>, live: Boolean, onNode: (String) -> Unit,
    onEdge: (Pair<String, String>) -> Unit, modifier: Modifier) {
    var zoom by remember { mutableFloatStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    var phase by remember { mutableFloatStateOf(1f) }
    // Everything already loaded when the graph appears is history: it never animates as if it were happening now.
    val seenUpTo = remember(snapshot.run.id) { maxOf(events.lastOrNull()?.eventId ?: 0L, snapshot.lastEventId) }
    val traffic = liveTraffic(events, seenUpTo, System.currentTimeMillis(), live)
    LaunchedEffect(traffic?.eventId, live) {
        phase = 1f
        if (live && traffic != null) {
            val start = withFrameNanos { it }
            do { phase = withFrameNanos { ((it - start) / 700_000_000f).coerceIn(0f, 1f) } } while (phase < 1f)
        }
    }
    // The halo breathes only around agents that are really working, and only while the stream is live; otherwise it holds still.
    val anyActive = snapshot.nodes.any { it.state.active }
    val halo = if (anyActive && live) rememberInfiniteTransition(label = "halo")
        .animateFloat(.15f, .45f, infiniteRepeatable(tween(900, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "a").value else .25f
    val c = MaterialTheme.colorScheme
    val colors = NodeState.entries.associateWith { stateColor(it) }
    val text = MaterialTheme.typography.labelSmall
    val measurer = androidx.compose.ui.text.rememberTextMeasurer()
    val latest by rememberUpdatedState(snapshot)
    val nodeClick by rememberUpdatedState(onNode)
    val edgeClick by rememberUpdatedState(onEdge)
    val edges = snapshot.messages.filter { it.to != "*" }.groupingBy { it.from to it.to }.eachCount()
    val latestEdges by rememberUpdatedState(edges.keys)
    Surface(modifier, shape = MaterialTheme.shapes.large, color = c.surfaceContainerLowest,
        border = BorderStroke(StudioHairlineWidth, c.outlineVariant)) {
        Box {
            Canvas(Modifier.fillMaxSize().semantics { contentDescription = "Team graph: ${snapshot.nodes.size} agents. Use the list below to open one." }
                .pointerInput(Unit) {
                    detectTransformGestures { centroid, drag, factor, _ ->
                        val newZoom = (zoom * factor).coerceIn(.5f, 3f)
                        pan = centroid - (centroid - pan) * (newZoom / zoom) + drag
                        zoom = newZoom
                    }
                }.pointerInput(Unit) {
                    detectTapGestures { tap ->
                        val pos = (tap - pan) / zoom
                        val points = graphPoints(latest.nodes, Size(size.width.toFloat(), size.height.toFloat()))
                        val nearest = latest.nodes.minByOrNull { (points.getValue(it.id) - pos).getDistance() }
                        if (nearest != null && (points.getValue(nearest.id) - pos).getDistance() < 32.dp.toPx()) nodeClick(nearest.id)
                        else {
                            val hit = latestEdges.mapNotNull { pair ->
                                val a = points[pair.first] ?: return@mapNotNull null
                                val b = points[pair.second] ?: return@mapNotNull null
                                pair to (0..20).minOf { (bezier(a, b, it / 20f) - pos).getDistance() }
                            }.minByOrNull { it.second }
                            if (hit != null && hit.second < 18.dp.toPx()) edgeClick(hit.first)
                        }
                    }
                }) {
                val points = graphPoints(snapshot.nodes, size)
                val board = points.getValue(boardId)
                val r = 22.dp.toPx()
                fun label(s: String, at: Offset, color: Color, mono: Boolean = false) {
                    val layout = measurer.measure(s, text.copy(color = color, fontFamily = if (mono) FontFamily.Monospace else text.fontFamily))
                    drawText(layout, topLeft = at - Offset(layout.size.width / 2f, layout.size.height / 2f))
                }
                withTransform({ translate(pan.x, pan.y); scale(zoom, zoom, pivot = Offset.Zero) }) {
                    snapshot.nodes.forEach { n ->
                        val a = points[n.parentId ?: boardId] ?: board
                        drawLine(c.outlineVariant, a, points.getValue(n.id), 1.dp.toPx(),
                            pathEffect = if (n.kind != NodeKind.LOCAL_AGENT) PathEffect.dashPathEffect(floatArrayOf(8f, 8f)) else null)
                    }
                    edges.forEach { (pair, count) ->
                        val a = points[pair.first]; val b = points[pair.second]
                        if (a != null && b != null) {
                            val k = curve(a, b)
                            drawPath(Path().apply { moveTo(a.x, a.y); quadraticTo(k.x, k.y, b.x, b.y) }, c.primary.copy(alpha = .45f),
                                style = Stroke((1 + ln(1.0 + count)).toFloat().dp.toPx(), cap = StrokeCap.Round))
                        }
                    }
                    val boardSize = Size(r * 3.2f, r * 1.2f)
                    drawRoundRect(c.surfaceContainerHigh, board - Offset(boardSize.width / 2, boardSize.height / 2), boardSize, CornerRadius(boardSize.height / 2))
                    drawRoundRect(c.outline, board - Offset(boardSize.width / 2, boardSize.height / 2), boardSize, CornerRadius(boardSize.height / 2),
                        style = Stroke(StudioHairlineWidth.toPx()))
                    label("Board · ${snapshot.blackboard.size}", board, c.onSurfaceVariant)
                    snapshot.nodes.forEach { n ->
                        val pos = points.getValue(n.id)
                        val nr = if (n.kind == NodeKind.LOCAL_AGENT) r else r * .62f
                        val color = colors.getValue(n.state)
                        if (n.state.active) drawCircle(color.copy(alpha = halo), nr + 7.dp.toPx(), pos)
                        drawCircle(c.surfaceContainerHigh, nr, pos)
                        drawCircle(color, nr, pos, style = Stroke(2.dp.toPx()))
                        n.contextUtilization?.let { u ->
                            val arc = nr + 4.dp.toPx()
                            drawArc(color.copy(alpha = .7f), -90f, (u.coerceIn(0.0, 1.0) * 360).toFloat(), false, pos - Offset(arc, arc),
                                Size(arc * 2, arc * 2), style = Stroke(1.5.dp.toPx(), cap = StrokeCap.Round))
                        }
                        label(initials(n.name), pos, c.onSurface)
                        label(n.name.take(18), pos + Offset(0f, nr + 12.dp.toPx()), c.onSurfaceVariant)
                        if (n.unreadCount > 0) {
                            val badge = pos + Offset(nr * .8f, -nr * .8f)
                            drawCircle(c.primary, 8.dp.toPx(), badge)
                            label(n.unreadCount.toString(), badge, c.onPrimary)
                        }
                    }
                    if (phase < 1f && traffic != null) {
                        val p = traffic.payload
                        val message = if (traffic.eventType == EventType.MSG_SENT) p.read<AgentMessage>("message") else null
                        val to = when (traffic.eventType) {
                            EventType.BLACKBOARD_UPDATE -> boardId
                            EventType.SPAWN -> p.read<SwarmNode>("node")?.id ?: traffic.nodeId
                            else -> message?.to
                        }
                        val from = message?.from ?: p.read<SwarmNode>("node")?.parentId ?: if (traffic.eventType == EventType.SPAWN) boardId else traffic.nodeId
                        val a = points[from]; val b = points[to]
                        if (a != null && b != null) {
                            val t = FastOutSlowInEasing.transform(phase)
                            drawCircle(c.primary, 4.dp.toPx(), bezier(a, b, t))
                            drawCircle(c.primary.copy(alpha = .25f), 9.dp.toPx(), bezier(a, b, t))
                        }
                    }
                }
            }
            if (zoom != 1f || pan != Offset.Zero) TextButton(onClick = { zoom = 1f; pan = Offset.Zero },
                modifier = Modifier.align(Alignment.TopEnd)) { Text("Reset view") }
            Telemetry("Pinch to zoom · tap an agent or a link", Modifier.align(Alignment.BottomStart).padding(10.dp))
        }
    }
}

@Composable private fun TeamRoster(snapshot: SwarmSnapshot, live: Boolean, onNode: (String) -> Unit, modifier: Modifier) {
    // Only questions that hold their agent count as "needs you"; an fyi question doesn't stop it.
    val blocking = snapshot.pending.filter { it.urgency == "critical" || (it.urgency == "important" && !it.expired) }.map { it.nodeId }.toSet()
    val ordered = remember(snapshot.nodes) {
        val locals = snapshot.nodes.filter { it.kind == NodeKind.LOCAL_AGENT }
        locals.flatMap { l -> listOf(l) + snapshot.nodes.filter { it.parentId == l.id && it.kind != NodeKind.LOCAL_AGENT } } +
            snapshot.nodes.filter { n -> n.kind != NodeKind.LOCAL_AGENT && locals.none { it.id == n.parentId } }
    }
    LazyColumn(modifier) {
        items(ordered, key = { it.id }) { n ->
            val sat = n.kind != NodeKind.LOCAL_AGENT
            val last = snapshot.outputs[n.id]?.trim()?.lineSequence()?.lastOrNull { it.isNotBlank() }
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Button, onClickLabel = "Open ${n.name}") { onNode(n.id) }
                .padding(start = if (sat) 36.dp else 4.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                AgentMonogram(n.name, size = if (sat) 28.dp else 36.dp, ring = stateColor(n.state))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(n.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false))
                        val retry = retryLabel(n.retry)
                        when {
                            retry != null -> SwarmPill(retry, MaterialTheme.colorScheme.tertiary, dot = true)
                            n.id in blocking -> SwarmPill("Needs you", MaterialTheme.colorScheme.tertiary, dot = true)
                            else -> SwarmPill(stateLabel(n.state), stateColor(n.state), dot = true, pulse = live && n.state.active)
                        }
                    }
                    Text(n.answeredBy?.let { "answered by $it" } ?: last ?: n.model.ifBlank { "—" }, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Column(horizontalAlignment = Alignment.End) {
                    Telemetry(usd(n.costUsd))
                    if (n.unreadCount > 0) Telemetry("${n.unreadCount} unread", color = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
}
