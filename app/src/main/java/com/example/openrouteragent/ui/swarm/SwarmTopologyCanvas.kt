package com.example.openrouteragent.ui.swarm

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import com.example.openrouteragent.data.swarm.*
import kotlin.math.*

private val graphInk = Color(0xFF314254)
private val graphSurface = Color(0xFF111923)
private const val boardId = "@blackboard"
private fun graphPoints(nodes: List<SwarmNode>, size: Size): Map<String, Offset> {
    val center = Offset(size.width / 2, size.height / 2)
    val radius = min(size.width,size.height) * .32f
    val peers = nodes.filter { it.kind == NodeKind.LOCAL_AGENT }.sortedBy { it.id }
    val result = linkedMapOf(boardId to center)
    fun polar(origin: Offset, r: Float, angle: Double) = origin + Offset((cos(angle)*r).toFloat(),(sin(angle)*r).toFloat())
    peers.forEachIndexed { i,node -> result[node.id] = polar(center,radius, -PI/2 + 2*PI*i/peers.size) }
    val satellites = nodes.filter { it.kind != NodeKind.LOCAL_AGENT }.groupBy { it.parentId }
    satellites.forEach { (parent, children) ->
        val origin = result[parent] ?: center
        val angle = atan2((origin.y-center.y).toDouble(),(origin.x-center.x).toDouble())
        children.sortedBy { it.id }.forEachIndexed { i, node ->
            result[node.id] = polar(origin, radius * .58f, angle + (i-(children.size-1)/2.0)*.9)
        }
    }
    return result
}
private fun curve(a: Offset,b: Offset): Offset = (a+b)/2f + Offset(-(b.y-a.y),(b.x-a.x))*.15f
private fun bezier(a: Offset,b: Offset,t: Float): Offset = a*(1-t)*(1-t)+curve(a,b)*2f*(1-t)*t+b*t*t
private fun DrawScope.graphLabel(text: String, at: Offset, size: Float = 11f, color: Color = Color(0xFFE1EAF4)) {
    val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color.toArgb(); textSize = size.dp.toPx(); textAlign = android.graphics.Paint.Align.CENTER
        typeface = android.graphics.Typeface.MONOSPACE
    }
    drawIntoCanvas { it.nativeCanvas.drawText(text,at.x,at.y,paint) }
}

@Composable internal fun SwarmTopologyCanvas(snapshot: SwarmSnapshot, events: List<SwarmEvent>, live: Boolean,
    onNode: (String) -> Unit, onEdge: (Pair<String,String>) -> Unit) {
    var zoom by remember { mutableFloatStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    var phase by remember { mutableFloatStateOf(1f) }
    val traffic = events.lastOrNull { it.eventType in setOf(EventType.MSG_SENT,EventType.SPAWN,EventType.BLACKBOARD_UPDATE) }
    LaunchedEffect(traffic?.eventId, live) {
        phase = 1f
        if (live && traffic != null) {
            val start = withFrameNanos { it }
            do { phase = withFrameNanos { ((it-start)/800_000_000f).coerceIn(0f,1f) } } while (phase < 1f)
        }
    }
    val latest by rememberUpdatedState(snapshot)
    val currentNodeClick by rememberUpdatedState(onNode)
    val currentEdgeClick by rememberUpdatedState(onEdge)
    val edges = snapshot.messages.groupingBy { it.from to it.to }.eachCount()
    val latestEdges by rememberUpdatedState(edges.keys)
    Column(Modifier.fillMaxSize()) {
        Text("Pan / pinch · tap node or link", color = Color(0xFF84919F))
        Canvas(Modifier.weight(1f).fillMaxWidth().border(1.dp,graphInk)
            .pointerInput(Unit) {
                detectTransformGestures { centroid, drag, factor, _ ->
                    val newZoom = (zoom*factor).coerceIn(.45f,4f)
                    pan = centroid - (centroid-pan)*(newZoom/zoom) + drag
                    zoom = newZoom
                }
            }.pointerInput(Unit) {
                detectTapGestures { tap ->
                    val pos = (tap-pan)/zoom
                    val points = graphPoints(latest.nodes, Size(size.width.toFloat(),size.height.toFloat()))
                    val nearest = latest.nodes.minByOrNull { (points.getValue(it.id)-pos).getDistance() }
                    if (nearest != null && (points.getValue(nearest.id)-pos).getDistance() < 37.dp.toPx()) currentNodeClick(nearest.id)
                    else {
                        val links = latestEdges + latest.nodes.mapNotNull { n -> n.parentId?.let { it to n.id } }
                        val hit = links.mapNotNull { pair ->
                            val a = points[pair.first] ?: return@mapNotNull null
                            val b = points[pair.second] ?: return@mapNotNull null
                            pair to (0..20).minOf { (bezier(a,b,it/20f)-pos).getDistance() }
                        }.minByOrNull { it.second }
                        if (hit != null && hit.second < 18.dp.toPx()) currentEdgeClick(hit.first)
                    }
                }
            }) {
            val points = graphPoints(snapshot.nodes,size)
            val board = points.getValue(boardId)
            val r = 26.dp.toPx()
            withTransform({ translate(pan.x,pan.y); scale(zoom,zoom,pivot = Offset.Zero) }) {
                snapshot.nodes.forEach { n ->
                    val a = points[n.parentId ?: boardId] ?: board
                    val b = points.getValue(n.id)
                    drawLine(if (n.state == NodeState.SUSPENDED) nodeColor(n.state) else graphInk,a,b,1.dp.toPx(),
                        pathEffect = if (n.kind != NodeKind.LOCAL_AGENT) PathEffect.dashPathEffect(floatArrayOf(6f,6f)) else null)
                }
                edges.forEach { (pair,count) ->
                    val a = points[pair.first]; val b = points[pair.second]
                    if (a != null && b != null) {
                        val c = curve(a,b)
                        drawPath(Path().apply { moveTo(a.x,a.y); quadraticTo(c.x,c.y,b.x,b.y) },Color(0xFF54A6BF),
                            style = Stroke((1+ln(1.0+count)).toFloat().dp.toPx()))
                    }
                }
                drawRoundRect(graphSurface,board-Offset(r*1.65f,r*.55f),Size(r*3.3f,r*1.1f),CornerRadius(r*.55f))
                drawRoundRect(Color(0xFF54D7E8),board-Offset(r*1.65f,r*.55f),Size(r*3.3f,r*1.1f),CornerRadius(r*.55f),style = Stroke(1.dp.toPx()))
                graphLabel("BLACKBOARD",board+Offset(0f,4.dp.toPx()),9f)
                snapshot.nodes.forEach { n ->
                    val pos = points.getValue(n.id)
                    val nr = if (n.kind == NodeKind.LOCAL_AGENT) r else r*.65f
                    val color = nodeColor(n.state)
                    when (n.kind) {
                        NodeKind.LOCAL_AGENT -> {
                            val top = pos-Offset(nr,nr)
                            drawRoundRect(graphSurface,top,Size(nr*2,nr*2),CornerRadius(nr*.28f))
                            drawRoundRect(color,top,Size(nr*2,nr*2),CornerRadius(nr*.28f),style = Stroke(1.dp.toPx()))
                        }
                        NodeKind.OR_SUBAGENT -> { drawCircle(graphSurface,nr,pos); drawCircle(color,nr,pos,style = Stroke(1.dp.toPx())) }
                        NodeKind.OR_ADVISOR -> {
                            val path = Path().apply { moveTo(pos.x,pos.y-nr); lineTo(pos.x+nr,pos.y); lineTo(pos.x,pos.y+nr); lineTo(pos.x-nr,pos.y); close() }
                            drawPath(path,graphSurface); drawPath(path,color,style = Stroke(1.dp.toPx()))
                        }
                    }
                    val arc = nr+5.dp.toPx()
                    drawCircle(color.copy(alpha=.25f),arc,pos,style = Stroke(2.dp.toPx()))
                    n.contextUtilization?.let { utilization ->
                        drawArc(color,-90f,(utilization.coerceIn(0.0,100.0)*3.6).toFloat(),false,pos-Offset(arc,arc),Size(arc*2,arc*2),style = Stroke(2.dp.toPx()))
                    }
                    graphLabel(n.name.take(15),pos+Offset(0f,3.dp.toPx()),9f)
                    graphLabel(n.model.substringAfterLast('/').take(19),pos+Offset(0f,nr+17.dp.toPx()),9f)
                    graphLabel(usd(n.costUsd),pos+Offset(0f,nr+29.dp.toPx()),9f,color)
                    if (n.unreadCount > 0) {
                        val badge = pos+Offset(nr,-nr)
                        drawCircle(Color(0xFF54D7E8),8.dp.toPx(),badge)
                        graphLabel(n.unreadCount.toString(),badge+Offset(0f,3.dp.toPx()),9f,Color.Black)
                    }
                }
                if (phase < 1f && traffic != null) {
                    val p = traffic.payload
                    val message = if (traffic.eventType == EventType.MSG_SENT) p.read<AgentMessage>("message") else null
                    val to = when (traffic.eventType) {
                        EventType.BLACKBOARD_UPDATE -> boardId
                        EventType.SPAWN -> p.read<SwarmNode>("node")?.id ?: traffic.nodeId
                        else -> message?.to ?: p.str("to")
                    }
                    val from = message?.from ?: p.str("from") ?: p.str("parentId") ?: p.read<SwarmNode>("node")?.parentId
                        ?: if (traffic.eventType == EventType.SPAWN) boardId else traffic.nodeId
                    val a = points[from]; val b = points[to]
                    if (a != null && b != null) {
                        val pos = bezier(a,b,phase)
                        drawCircle(Color(0xFF54D7E8),4.dp.toPx(),pos)
                        graphLabel((message?.subject ?: p.str("subject") ?: traffic.eventType.name).take(18),pos-Offset(0f,9.dp.toPx()),9f)
                    }
                }
            }
        }
    }
}
