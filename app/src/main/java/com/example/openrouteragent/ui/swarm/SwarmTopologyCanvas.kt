package com.example.openrouteragent.ui.swarm

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.openrouteragent.StudioDarkColorScheme
import com.example.openrouteragent.StudioHairlineWidth
import com.example.openrouteragent.data.swarm.*
import kotlinx.coroutines.delay
import kotlin.math.*

private const val boardId = "@blackboard"
private val graphBackground = Color(0xFF111318)
private val boardWidth = 84.dp
private val boardHeight = 28.dp
private val hintLaneHeight = 40.dp
private val SwarmNode.graphRadius get() = if (kind == NodeKind.LOCAL_AGENT) 21.dp else 16.dp

internal data class TopologyLayout(val points: Map<String, Offset>, val center: Offset, val scale: Float)

internal fun topologyLayout(nodes: List<SwarmNode>, size: Size, density: Density, reserveHint: Boolean): TopologyLayout = with(density) {
    val peers = nodes.filter { it.kind == NodeKind.LOCAL_AGENT }.sortedBy { it.id }
    val satellites = nodes.filter { it.kind != NodeKind.LOCAL_AGENT }
        .sortedWith(compareBy<SwarmNode> { it.parentId }.thenBy { it.id })
    val points = mutableMapOf(boardId to Offset.Zero)

    // Size each orbit by its shortest chord, so adding agents cannot squeeze circles together.
    fun radiusFor(count: Int, minimum: Float): Float = if (count < 2) minimum
        else max(minimum, 60.dp.toPx() / (2 * sin(PI / count)).toFloat())

    fun placeOrbit(agents: List<SwarmNode>, radius: Float, parentAngle: Double? = null) {
        val step = 2 * PI / agents.size
        val start = parentAngle ?: (-PI / 2 + if (agents.size > 1) step / 2 else 0.0)
        agents.forEachIndexed { index, node ->
            val angle = start + step * index
            points[node.id] = Offset(cos(angle).toFloat(), sin(angle).toFloat()) * radius
        }
    }

    val peerRadius = radiusFor(peers.size, 76.dp.toPx())
    if (peers.isNotEmpty()) placeOrbit(peers, peerRadius)
    if (satellites.isNotEmpty()) {
        val parent = satellites.singleOrNull()?.parentId?.let(points::get)
        val parentAngle = parent?.let { atan2(it.y.toDouble(), it.x.toDouble()) }
        val minimum = if (peers.isEmpty()) peerRadius else peerRadius + 60.dp.toPx()
        placeOrbit(satellites, radiusFor(satellites.size, minimum), parentAngle)
    }

    val graphHeight = size.height - if (reserveHint) hintLaneHeight.toPx() else 0f
    val padding = 10.dp.toPx()
    var halfWidth = boardWidth.toPx() / 2
    var halfHeight = boardHeight.toPx() / 2
    nodes.forEach { node ->
        val pos = points.getValue(node.id)
        val footprint = node.graphRadius.toPx() + 6.dp.toPx()
        halfWidth = max(halfWidth, abs(pos.x) + footprint)
        halfHeight = max(halfHeight, abs(pos.y) + footprint)
    }
    val scale = min((size.width / 2 - padding) / halfWidth, (graphHeight / 2 - padding) / halfHeight).coerceIn(.01f, 1f)
    TopologyLayout(points, Offset(size.width / 2, graphHeight / 2), scale)
}

private fun curve(a: Offset, b: Offset): Offset = (a + b) / 2f + Offset(-(b.y - a.y), (b.x - a.x)) * .15f
private fun bezier(a: Offset, b: Offset, t: Float): Offset = a * (1 - t) * (1 - t) + curve(a, b) * 2f * (1 - t) * t + b * t * t
private fun initials(name: String) = name.split(' ', '_', '-').filter { it.isNotBlank() }.take(2).joinToString("") { it.take(1).uppercase() }.ifBlank { "?" }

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
        MaterialTheme(colorScheme = StudioDarkColorScheme) {
            TeamGraph(snapshot, events, live && connected, onNode, onEdge, Modifier.weight(1f).fillMaxWidth())
        }
        TeamRoster(snapshot, live && connected, onNode, Modifier.weight(1f).fillMaxWidth())
    }
}

@Composable private fun TeamGraph(snapshot: SwarmSnapshot, events: List<SwarmEvent>, live: Boolean, onNode: (String) -> Unit,
    onEdge: (Pair<String, String>) -> Unit, modifier: Modifier) {
    var zoom by remember(snapshot.run.id) { mutableFloatStateOf(1f) }
    var pan by remember(snapshot.run.id) { mutableStateOf(Offset.Zero) }
    var showHint by rememberSaveable(snapshot.run.id) { mutableStateOf(true) }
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
    val c = MaterialTheme.colorScheme
    val colors = NodeState.entries.associateWith { state ->
        when (state) {
            NodeState.IDLE, NodeState.PAUSED -> c.onSurfaceVariant.copy(alpha = .75f)
            else -> stateColor(state)
        }
    }
    val typography = MaterialTheme.typography
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val canvasTextDensity = Density(density.density, fontScale = 1f)
    val latestNodes by rememberUpdatedState(snapshot.nodes)
    val nodeClick by rememberUpdatedState(onNode)
    val edgeClick by rememberUpdatedState(onEdge)
    val edges = remember(snapshot.messages) {
        snapshot.messages.filter { it.to != "*" }.groupingBy { it.from to it.to }.eachCount()
    }
    val latestEdges by rememberUpdatedState(edges.keys)
    Surface(modifier, shape = MaterialTheme.shapes.large, color = graphBackground,
        border = BorderStroke(StudioHairlineWidth, c.outline)) {
        BoxWithConstraints {
            val hintFits = maxHeight >= 180.dp && with(density) { typography.labelSmall.lineHeight.toDp() } + 20.dp <= hintLaneHeight
            LaunchedEffect(snapshot.run.id, showHint, hintFits) {
                if (showHint && hintFits) {
                    delay(4_000)
                    showHint = false
                }
            }
            val viewport = Size(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
            val layout = remember(snapshot.nodes, viewport, density, hintFits) {
                topologyLayout(snapshot.nodes, viewport, density, reserveHint = hintFits)
            }
            val latestLayout by rememberUpdatedState(layout)
            Canvas(Modifier.fillMaxSize().topologyGrid()
                .semantics { contentDescription = "Team graph: ${snapshot.nodes.size} agents. Use the list below to open one." }
                .pointerInput(snapshot.run.id) {
                    detectTransformGestures { centroid, drag, factor, _ ->
                        showHint = false
                        val newZoom = (zoom * factor).coerceIn(.5f, 3f)
                        pan = centroid - (centroid - pan) * (newZoom / zoom) + drag
                        zoom = newZoom
                    }
                }.pointerInput(snapshot.run.id) {
                    detectTapGestures { tap ->
                        showHint = false
                        val graph = latestLayout
                        val scale = graph.scale * zoom
                        val pos = (tap - pan - graph.center * zoom) / scale
                        val points = graph.points
                        val nearest = latestNodes.minByOrNull { (points.getValue(it.id) - pos).getDistance() }
                        if (nearest != null) {
                            val distance = (points.getValue(nearest.id) - pos).getDistance() * scale
                            if (distance <= maxOf(18.dp.toPx(), (nearest.graphRadius + 4.dp).toPx() * scale)) {
                                nodeClick(nearest.id)
                                return@detectTapGestures
                            }
                        }
                        val hit = latestEdges.mapNotNull { pair ->
                            val a = points[pair.first] ?: return@mapNotNull null
                            val b = points[pair.second] ?: return@mapNotNull null
                            pair to (0..20).minOf { (bezier(a, b, it / 20f) - pos).getDistance() }
                        }.minByOrNull { it.second }
                        if (hit != null && hit.second * scale < 16.dp.toPx()) edgeClick(hit.first)
                    }
                }) {
                val points = layout.points
                val board = points.getValue(boardId)
                fun label(text: String, at: Offset, color: Color, style: TextStyle = typography.labelSmall) {
                    val measured = measurer.measure(text, style, density = canvasTextDensity)
                    drawText(measured, color = color, topLeft = at - Offset(measured.size.width / 2f, measured.size.height / 2f))
                }
                withTransform({
                    translate(pan.x + layout.center.x * zoom, pan.y + layout.center.y * zoom)
                    scale(layout.scale * zoom, layout.scale * zoom, pivot = Offset.Zero)
                }) {
                    snapshot.nodes.forEach { n ->
                        val a = points[n.parentId ?: boardId] ?: board
                        val dash = 4.dp.toPx()
                        drawLine(c.outline, a, points.getValue(n.id), 1.dp.toPx(),
                            pathEffect = if (n.kind != NodeKind.LOCAL_AGENT) PathEffect.dashPathEffect(floatArrayOf(dash, dash)) else null)
                    }
                    edges.forEach { (pair, count) ->
                        val a = points[pair.first]; val b = points[pair.second]
                        if (a != null && b != null) {
                            val k = curve(a, b)
                            drawPath(Path().apply { moveTo(a.x, a.y); quadraticTo(k.x, k.y, b.x, b.y) }, c.primary.copy(alpha = .45f),
                                style = Stroke((1 + ln(1.0 + count)).toFloat().dp.toPx(), cap = StrokeCap.Round))
                        }
                    }
                    val boardSize = Size(boardWidth.toPx(), boardHeight.toPx())
                    val boardTopLeft = board - Offset(boardSize.width / 2, boardSize.height / 2)
                    val boardCorner = CornerRadius(boardSize.height / 2)
                    drawRoundRect(c.surfaceContainerHighest, boardTopLeft, boardSize, boardCorner)
                    drawRoundRect(c.outline, boardTopLeft, boardSize, boardCorner, style = Stroke(1.dp.toPx()))
                    label("Board · ${snapshot.blackboard.size}", board, c.onSurfaceVariant)
                    snapshot.nodes.forEach { n ->
                        val pos = points.getValue(n.id)
                        val nr = n.graphRadius.toPx()
                        val color = colors.getValue(n.state)
                        if (n.state.active) drawCircle(color.copy(alpha = .13f), nr + 4.dp.toPx(), pos)
                        drawCircle(c.surfaceContainerHigh, nr, pos)
                        drawCircle(c.outline, nr, pos, style = Stroke(1.dp.toPx()))
                        n.contextUtilization?.let { u ->
                            val arc = nr - 2.5.dp.toPx()
                            drawArc(c.onSurfaceVariant.copy(alpha = .48f), -90f, (u.coerceIn(0.0, 1.0) * 360).toFloat(), false,
                                pos - Offset(arc, arc), Size(arc * 2, arc * 2), style = Stroke(1.dp.toPx(), cap = StrokeCap.Round))
                        }
                        label(initials(n.name), pos, c.onSurface, typography.labelMedium)
                        val status = pos + Offset(nr * .7f, nr * .7f)
                        drawCircle(graphBackground, 4.5.dp.toPx(), status)
                        drawCircle(color, 3.dp.toPx(), status)
                        if (n.unreadCount > 0) {
                            val badge = pos + Offset(nr * .7f, -nr * .7f)
                            val count = if (n.unreadCount > 99) "99+" else n.unreadCount.toString()
                            drawCircle(c.primary, 9.dp.toPx(), badge)
                            label(count, badge, c.onPrimary, typography.labelSmall.copy(fontSize = 8.sp))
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
            if (zoom != 1f || pan != Offset.Zero) {
                IconButton(onClick = {
                    zoom = 1f
                    pan = Offset.Zero
                    showHint = false
                }, modifier = Modifier.align(Alignment.TopEnd).padding(4.dp).size(48.dp)) {
                    Box(Modifier.size(34.dp).background(c.surfaceContainerHighest.copy(alpha = .84f), CircleShape),
                        contentAlignment = Alignment.Center) {
                        Icon(Icons.Default.Refresh, "Reset view", Modifier.size(18.dp), tint = c.onSurface)
                    }
                }
            }
            AnimatedVisibility(visible = showHint && hintFits, enter = EnterTransition.None, exit = fadeOut(tween(220)),
                modifier = Modifier.align(Alignment.BottomCenter).padding(horizontal = 8.dp, vertical = 6.dp)) {
                Text("Pinch to zoom · Tap to inspect",
                    Modifier.background(c.surfaceContainerHighest.copy(alpha = .84f), CircleShape).padding(horizontal = 10.dp, vertical = 4.dp),
                    color = c.onSurfaceVariant, style = typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

private fun Modifier.topologyGrid() = drawWithCache {
    val spacing = 16.dp.toPx()
    val columns = (size.width / spacing).toInt()
    val rows = (size.height / spacing).toInt()
    val dots = buildList {
        for (column in 0 until columns) {
            for (row in 0 until rows) {
                add(Offset((column + .5f) * spacing, (row + .5f) * spacing))
            }
        }
    }
    onDrawBehind { drawPoints(dots, PointMode.Points, Color.White.copy(alpha = .05f), 2.dp.toPx(), StrokeCap.Round) }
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
