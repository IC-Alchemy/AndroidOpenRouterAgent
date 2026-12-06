package com.example.openrouteragent.ui.swarm

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.openrouteragent.StudioHairlineWidth
import com.example.openrouteragent.data.swarm.*

/** Where the money and the talk went: headline numbers, spend per agent, busiest conversations, and the board. */
@Composable internal fun SwarmAnalyticsView(snapshot: SwarmSnapshot) {
    var item by remember { mutableStateOf<BlackboardItem?>(null) }
    val names = snapshot.nodes.associate { it.id to it.name }
    val nodes = snapshot.nodes.sortedByDescending { it.costUsd }
    val maxCost = (nodes.maxOfOrNull { it.costUsd } ?: 0.0).coerceAtLeast(1e-9)
    val pairs = snapshot.messages.filter { it.to != "*" }.groupingBy { it.from to it.to }.eachCount().entries.sortedByDescending { it.value }.take(6)
    val tokensIn = snapshot.nodes.sumOf { it.promptTokens }; val tokensOut = snapshot.nodes.sumOf { it.completionTokens }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StatTile("Spent", usd(snapshot.run.spent), "of ${usdShort(snapshot.run.maxBudget)}", Modifier.weight(1f))
            StatTile("Tokens", compactTokens(tokensIn + tokensOut), "${compactTokens(tokensIn)} in · ${compactTokens(tokensOut)} out", Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StatTile("Messages", snapshot.messages.size.toString(), "${pairs.size} conversations", Modifier.weight(1f))
            StatTile("Board", snapshot.blackboard.size.toString(),
                "${snapshot.blackboard.count { it.kind == "TASK" }} tasks · ${snapshot.blackboard.count { it.kind != "TASK" }} artifacts", Modifier.weight(1f))
        }
        SwarmSectionHeader("Spend by agent")
        if (nodes.isEmpty()) Text("No agents yet.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        nodes.forEach { n -> key(n.id) { Bar(n.name, usd(n.costUsd), "${compactTokens(n.promptTokens + n.completionTokens)} tok", (n.costUsd / maxCost).toFloat()) } }
        SwarmSectionHeader("Busiest conversations")
        if (pairs.isEmpty()) Text("No messages between agents yet.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        val maxPair = pairs.maxOfOrNull { it.value }?.coerceAtLeast(1) ?: 1
        pairs.forEach { (pair, count) ->
            Bar("${names[pair.first] ?: if (pair.first == "HUMAN") "You" else "Agent"} → ${names[pair.second] ?: "Agent"}", count.toString(), null,
                count.toFloat() / maxPair, MaterialTheme.colorScheme.secondary)
        }
        SwarmSectionHeader("Board")
        if (snapshot.blackboard.isEmpty()) Text("Tasks and artifacts appear here.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        else Surface(shape = MaterialTheme.shapes.medium, border = BorderStroke(StudioHairlineWidth, MaterialTheme.colorScheme.outlineVariant)) {
            Column { snapshot.blackboard.sortedByDescending { it.updatedAt }.forEach { b -> key(b.id) { BoardItemRow(b, names[b.ownerNodeId]) { item = b } } } }
        }
        Spacer(Modifier.height(8.dp))
    }
    item?.let { BoardItemSheet(it, names[it.ownerNodeId]) { item = null } }
}

@Composable private fun StatTile(label: String, value: String, sub: String, modifier: Modifier) {
    Surface(modifier.semantics(mergeDescendants = true) {}, shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(StudioHairlineWidth, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = MaterialTheme.typography.headlineSmall, maxLines = 1)
            Telemetry(sub)
        }
    }
}

@Composable private fun Bar(label: String, value: String, sub: String?, fraction: Float, color: Color = MaterialTheme.colorScheme.primary) {
    val animated by animateFloatAsState(fraction.coerceIn(0f, 1f), label = "bar")
    Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) { contentDescription = "$label: $value" },
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            sub?.let { Telemetry(it, Modifier.padding(end = 8.dp)) }
            Telemetry(value, color = MaterialTheme.colorScheme.onSurface)
        }
        Box(Modifier.fillMaxWidth().height(6.dp).clip(MaterialTheme.shapes.extraSmall).background(MaterialTheme.colorScheme.surfaceContainerHigh)) {
            Box(Modifier.fillMaxWidth(animated.coerceAtLeast(.01f)).fillMaxHeight().clip(MaterialTheme.shapes.extraSmall).background(color))
        }
    }
}
