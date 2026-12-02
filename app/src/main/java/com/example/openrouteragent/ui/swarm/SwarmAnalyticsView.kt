package com.example.openrouteragent.ui.swarm

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.example.openrouteragent.MarkdownText
import com.example.openrouteragent.data.swarm.*

@Composable internal fun SwarmAnalyticsView(snapshot: SwarmSnapshot) {
    var item by remember { mutableStateOf<BlackboardItem?>(null) }
    val nodes = snapshot.nodes.sortedByDescending { it.costUsd }
    val maxTokens = (nodes.maxOfOrNull { it.promptTokens + it.completionTokens } ?: 0).coerceAtLeast(1)
    val maxCost = (nodes.maxOfOrNull { it.costUsd } ?: 0.0).coerceAtLeast(.000001)
    val counts = snapshot.messages.groupingBy { it.from to it.to }.eachCount()
    val maxCount = (counts.values.maxOrNull() ?: 0).coerceAtLeast(1)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()),verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Cost & tokens",style = MaterialTheme.typography.titleMedium)
        Text("Blue prompt / cyan completion / amber cost · separate scales")
        nodes.forEach { n ->
            Text("${n.name} · ${n.kind} · ${usd(n.costUsd)}",fontFamily = FontFamily.Monospace)
            Text("${n.promptTokens} in / ${n.completionTokens} out")
            Canvas(Modifier.fillMaxWidth().height(18.dp)) {
                val a = (n.promptTokens.toDouble()/maxTokens*size.width).toFloat()
                val b = (n.completionTokens.toDouble()/maxTokens*size.width).toFloat()
                drawRect(Color(0xFF81A9FF),Offset.Zero,Size(a,size.height*.45f))
                drawRect(Color(0xFF54D7E8),Offset(a,0f),Size(b,size.height*.45f))
                drawRect(Color(0xFFF0B65A),Offset(0f,size.height*.6f),Size((n.costUsd/maxCost*size.width).toFloat(),size.height*.4f))
            }
        }
        Text("Peer traffic · from × to",style = MaterialTheme.typography.titleMedium)
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            Column(Modifier.width(80.dp)) {
                Spacer(Modifier.height(36.dp))
                nodes.forEach { Text(it.name.take(12),Modifier.height(36.dp)) }
            }
            nodes.forEach { to ->
                Column(Modifier.width(54.dp)) {
                    Text(to.name.take(6),Modifier.height(36.dp))
                    nodes.forEach { from ->
                        val count = counts[from.id to to.id] ?: 0
                        Surface(color = Color(0xFF54D7E8).copy(alpha = .06f+.7f*count/maxCount),
                            modifier = Modifier.fillMaxWidth().height(36.dp).border(1.dp,Color(0xFF314254))) {
                            Box(Modifier.padding(6.dp)) { Text(count.toString(),fontFamily = FontFamily.Monospace) }
                        }
                    }
                }
            }
        }
        Text("Blackboard",style = MaterialTheme.typography.titleMedium)
        snapshot.blackboard.forEach { b ->
            OutlinedButton(onClick = { item = b },modifier = Modifier.fillMaxWidth()) { Text("${b.kind} · ${b.title}") }
        }
    }
    item?.let { b ->
        AlertDialog(onDismissRequest = { item = null },title = { Text(b.title) },
            text = { Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState())) { MarkdownText(b.content) } },
            confirmButton = { TextButton(onClick = { item = null }) { Text("Close") } })
    }
}
