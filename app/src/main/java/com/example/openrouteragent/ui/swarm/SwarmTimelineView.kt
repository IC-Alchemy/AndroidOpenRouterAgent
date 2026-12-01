package com.example.openrouteragent.ui.swarm

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.example.openrouteragent.data.swarm.*

private data class Span(val node: String, val from: Long, val to: Long, val state: NodeState)
private fun timelineSpans(baseline: SwarmSnapshot?, events: List<SwarmEvent>): List<Span> {
    var snapshot = baseline ?: return emptyList()
    val active = mutableMapOf<String,Pair<Long,NodeState>>()
    val first = events.firstOrNull()?.timestamp ?: return emptyList()
    val spans = mutableListOf<Span>()
    snapshot.nodes.forEach { active[it.id] = first to it.state }
    events.forEach { e ->
        snapshot = SwarmReducer.apply(snapshot,e)
        snapshot.nodes.forEach { n ->
            val previous = active[n.id]
            if (previous?.second != n.state) {
                if (previous != null) spans += Span(n.id,previous.first,e.timestamp,previous.second)
                active[n.id] = e.timestamp to n.state
            }
        }
    }
    val end = events.last().timestamp
    active.forEach { (id,v) -> spans += Span(id,v.first,end,v.second) }
    return spans
}

@Composable internal fun SwarmTimelineView(ui: SwarmUiState, onReplay: (Int?) -> Unit) {
    val all = ui.events
    val events = ui.replayEvents
    val nodes = ui.snapshot?.nodes.orEmpty().sortedWith(compareBy<SwarmNode> { it.parentId ?: it.id }.thenBy { it.parentId != null }.thenBy { it.id })
    val spans = remember(ui.baseline,events) { timelineSpans(ui.baseline,events) }
    val first = all.firstOrNull()?.timestamp ?: 0
    val last = all.lastOrNull()?.timestamp ?: first
    val duration = (last-first).coerceAtLeast(1)
    val contentWidth = (all.size*8).coerceIn(340,8000).dp
    val rowHeight = 44.dp
    Column(Modifier.fillMaxSize()) {
        Text("Execution history · ${all.size} events")
        if ((ui.baseline?.lastEventId ?: 0) > 0) Text("Replay begins at snapshot event ${ui.baseline?.lastEventId}. Earlier history was not supplied.")
        if (all.isEmpty()) Text("Waiting for events.")
        Row(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            Column(Modifier.width(102.dp)) {
                nodes.forEach { node ->
                    Box(Modifier.height(rowHeight).padding(start = if (node.parentId == null) 0.dp else 12.dp)) {
                        Text(node.name, maxLines = 2, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            Box(Modifier.weight(1f).horizontalScroll(rememberScrollState())) {
                Canvas(Modifier.width(contentWidth).height(rowHeight * nodes.size.coerceAtLeast(1))) {
                    val lane = rowHeight.toPx()
                    fun x(t: Long) = ((t-first).toDouble()/duration*size.width).toFloat().coerceIn(0f,size.width)
                    nodes.forEachIndexed { i,_ -> drawLine(Color(0xFF314254),Offset(0f,(i+1)*lane),Offset(size.width,(i+1)*lane)) }
                    spans.forEach { span ->
                        val i = nodes.indexOfFirst { it.id == span.node }
                        if (i >= 0) drawRect(nodeColor(span.state),Offset(x(span.from),i*lane+8.dp.toPx()),
                            Size((x(span.to)-x(span.from)).coerceAtLeast(2.dp.toPx()),lane-16.dp.toPx()))
                    }
                    events.filter { it.eventType == EventType.MSG_SENT || it.eventType == EventType.SPAWN }.forEach { e ->
                        val msg = e.payload.read<AgentMessage>("message")
                        val child = e.payload.read<SwarmNode>("node")
                        val from = msg?.from ?: child?.parentId ?: e.payload.str("from") ?: e.payload.str("parentId")
                        val to = msg?.to ?: child?.id ?: e.payload.str("to") ?: e.nodeId
                        val a = nodes.indexOfFirst { it.id == from }; val b = nodes.indexOfFirst { it.id == to }
                        if (a >= 0 && b >= 0 && a != b) {
                            val px = x(e.timestamp); val y1 = (a+.5f)*lane; val y2 = (b+.5f)*lane
                            val color = Color.White
                            drawLine(color,Offset(px,y1),Offset(px,y2),1.dp.toPx())
                            val sign = if (b>a) -1 else 1
                            drawLine(color,Offset(px,y2),Offset(px-5.dp.toPx(),y2+sign*5.dp.toPx()))
                            drawLine(color,Offset(px,y2),Offset(px+5.dp.toPx(),y2+sign*5.dp.toPx()))
                        }
                    }
                    val play = x(events.lastOrNull()?.timestamp ?: first)
                    drawLine(Color(0xFF54D7E8),Offset(play,0f),Offset(play,size.height),2.dp.toPx())
                }
            }
        }
        Text("Blue thinking · violet tools · amber waiting · cyan human")
        if (all.isNotEmpty()) Slider(value = (ui.replayIndex ?: all.size).toFloat(),
            onValueChange = { onReplay(it.toInt()) }, valueRange = 0f..all.size.toFloat())
        Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Event ${ui.visible?.lastEventId ?: 0}")
            TextButton(onClick = { onReplay(null) }) { Text("Jump to live") }
        }
    }
}
