package com.example.openrouteragent.ui.swarm

import androidx.compose.animation.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.openrouteragent.StudioHairlineWidth
import com.example.openrouteragent.data.swarm.HumanInput
import kotlinx.coroutines.delay

internal val urgencyOrder = mapOf("critical" to 0, "important" to 1, "fyi" to 2)
internal fun sortQuestions(pending: List<HumanInput>) =
    pending.sortedWith(compareBy<HumanInput>({ urgencyOrder[it.urgency] ?: 1 }, { it.expired }, { it.requestId?.toLongOrNull() ?: 0 }))

@Composable internal fun urgencyColor(q: HumanInput): Color = when {
    q.urgency == "critical" -> MaterialTheme.colorScheme.error
    q.urgency == "important" && !q.expired -> MaterialTheme.colorScheme.tertiary
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}
internal fun urgencyLabel(q: HumanInput) = when {
    q.urgency == "critical" -> "Swarm paused"
    q.urgency == "important" && q.expired -> "Went ahead"
    q.urgency == "important" -> "Waiting"
    else -> "No rush"
}

/** "4:05" until [expiresAt], ticking each second; null when there is no deadline or it passed. */
@Composable internal fun rememberCountdown(expiresAt: Long?): String? {
    if (expiresAt == null) return null
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(expiresAt) { while (now < expiresAt) { delay(1000); now = System.currentTimeMillis() } }
    val left = (expiresAt - now) / 1000
    return if (left <= 0) null else "%d:%02d".format(left / 60, left % 60)
}

/** Open questions above the canvas, most urgent first. Tapping one opens that agent's inspector to answer. */
@Composable internal fun SwarmQuestionsBanner(pending: List<HumanInput>, names: Map<String, String>, onOpen: (String) -> Unit,
    modifier: Modifier = Modifier) {
    val sorted = remember(pending) { sortQuestions(pending) }
    AnimatedVisibility(sorted.isNotEmpty(), modifier, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
        val top = sorted.firstOrNull() ?: return@AnimatedVisibility
        val accent = urgencyColor(top)
        val countdown = if (top.urgency == "important" && !top.expired) rememberCountdown(top.expiresAt) else null
        val who = names[top.nodeId] ?: "An agent"
        Surface(onClick = { onOpen(top.nodeId) }, shape = MaterialTheme.shapes.medium,
            color = if (top.urgency == "critical") MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
            border = BorderStroke(StudioHairlineWidth, accent.copy(alpha = .5f)),
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "$who asks: ${top.question}. Open to answer." }) {
            Row(Modifier.padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SwarmPill(urgencyLabel(top), accent, dot = true, pulse = top.urgency != "fyi" && !top.expired)
                        Text(who, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false))
                        countdown?.let { Telemetry(it, color = accent) }
                        if (sorted.size > 1) Telemetry("+${sorted.size - 1}")
                    }
                    Text(top.question, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        color = if (top.urgency == "critical") MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurface)
                    if (top.urgency != "critical") top.assumption?.let {
                        Text("${if (top.expired) "Went with" else "Otherwise"}: $it", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                Icon(Icons.Default.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
