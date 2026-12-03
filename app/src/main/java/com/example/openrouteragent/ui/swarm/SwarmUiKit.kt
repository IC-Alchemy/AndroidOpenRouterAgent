package com.example.openrouteragent.ui.swarm

import androidx.compose.animation.core.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.example.openrouteragent.StudioHairlineWidth
import com.example.openrouteragent.data.swarm.NodeState
import java.util.Locale

// Shared building blocks for the swarm screens: one place for state colours, labels and small studio components.

internal fun usd(v: Double) = String.format(Locale.US, "$%.3f", v)
internal fun usdShort(v: Double) = String.format(Locale.US, if (v >= 10) "$%.1f" else "$%.2f", v)

/** State colours come from theme roles so light, dark and OLED all read correctly. */
@Composable internal fun stateColor(state: NodeState): Color {
    val c = MaterialTheme.colorScheme
    return when (state) {
        NodeState.THINKING, NodeState.TOOL_CALL -> c.primary
        NodeState.WAITING_HUMAN -> c.tertiary
        NodeState.WAITING_PEER, NodeState.SUSPENDED -> c.onSurfaceVariant
        NodeState.DONE -> c.secondary
        NodeState.ERROR -> c.error
        NodeState.PAUSED, NodeState.IDLE -> c.outline
    }
}

internal fun stateLabel(state: NodeState) = when (state) {
    NodeState.IDLE -> "Idle"
    NodeState.THINKING -> "Thinking"
    NodeState.TOOL_CALL -> "Using a tool"
    NodeState.SUSPENDED -> "Suspended"
    NodeState.WAITING_PEER -> "Waiting on a peer"
    NodeState.WAITING_HUMAN -> "Needs you"
    NodeState.PAUSED -> "Paused"
    NodeState.DONE -> "Done"
    NodeState.ERROR -> "Error"
}

internal val NodeState.active get() = this == NodeState.THINKING || this == NodeState.TOOL_CALL

/** Section title: titleSmall, marked as a heading for screen readers, with an optional trailing slot. */
@Composable internal fun SwarmSectionHeader(title: String, modifier: Modifier = Modifier, trailing: @Composable RowScope.() -> Unit = {}) {
    Row(modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f).semantics { heading() })
        trailing()
    }
}

/** A round monogram for an agent; the ring shows its state. */
@Composable internal fun AgentMonogram(name: String, modifier: Modifier = Modifier, size: Dp = 36.dp,
    ring: Color? = null, lead: Boolean = false) {
    val c = MaterialTheme.colorScheme
    val initials = name.split(' ', '_', '-').filter { it.isNotBlank() }.take(2).joinToString("") { it.take(1).uppercase() }.ifBlank { "?" }
    Surface(modifier.size(size), shape = CircleShape, color = if (lead) c.primaryContainer else c.surfaceContainerHigh,
        contentColor = if (lead) c.onPrimaryContainer else c.onSurface,
        border = ring?.let { BorderStroke(2.dp, it) } ?: BorderStroke(StudioHairlineWidth, c.outlineVariant)) {
        Box(contentAlignment = Alignment.Center) { Text(initials, style = MaterialTheme.typography.labelLarge) }
    }
}

/** A small tonal pill: state, urgency or role. */
@Composable internal fun SwarmPill(text: String, color: Color, modifier: Modifier = Modifier, dot: Boolean = false, pulse: Boolean = false) {
    Surface(modifier, shape = CircleShape, color = color.copy(alpha = .12f), contentColor = color,
        border = BorderStroke(StudioHairlineWidth, color.copy(alpha = .35f))) {
        Row(Modifier.padding(horizontal = 8.dp, vertical = 3.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            if (dot) PulseDot(color, pulse)
            Text(text, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** A status dot that breathes while work is happening. Opacity only, so it never costs a layout. */
@Composable internal fun PulseDot(color: Color, pulse: Boolean, size: Dp = 6.dp) {
    val alpha = if (pulse) {
        val t = rememberInfiniteTransition(label = "pulse")
        t.animateFloat(1f, .35f, infiniteRepeatable(tween(700, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "alpha").value
    } else 1f
    Box(Modifier.size(size).alpha(alpha).clip(CircleShape).background(color))
}

/** Telemetry text: monospace label style, muted. */
@Composable internal fun Telemetry(text: String, modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Text(text, modifier, style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace), color = color,
        maxLines = 1, overflow = TextOverflow.Ellipsis)
}

/** A content-shaped loading placeholder with a soft opacity sweep. */
@Composable internal fun SkeletonBlock(modifier: Modifier) {
    val t = rememberInfiniteTransition(label = "skeleton")
    val alpha by t.animateFloat(.45f, .9f, infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "alpha")
    Box(modifier.alpha(alpha).clip(MaterialTheme.shapes.extraSmall).background(MaterialTheme.colorScheme.surfaceContainerHigh))
}

/** Centered empty or error state with an optional action. */
@Composable internal fun SwarmEmptyState(title: String, body: String, modifier: Modifier = Modifier,
    action: (@Composable () -> Unit)? = null) {
    Column(modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 32.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        action?.let { Spacer(Modifier.height(4.dp)); it() }
    }
}

/** Material's pause glyph; material-icons-core doesn't ship it. */
internal val PauseIcon: androidx.compose.ui.graphics.vector.ImageVector by lazy {
    androidx.compose.ui.graphics.vector.ImageVector.Builder("Pause", 24.dp, 24.dp, 24f, 24f).addPath(
        androidx.compose.ui.graphics.vector.PathParser().parsePathString("M6 5h4v14H6z M14 5h4v14h-4z").toNodes(),
        fill = androidx.compose.ui.graphics.SolidColor(Color.Black)).build()
}

/** Material's history (clock with a back arrow) glyph; material-icons-core doesn't ship it. */
internal val HistoryIcon: androidx.compose.ui.graphics.vector.ImageVector by lazy {
    androidx.compose.ui.graphics.vector.ImageVector.Builder("History", 24.dp, 24.dp, 24f, 24f).addPath(
        androidx.compose.ui.graphics.vector.PathParser().parsePathString(
            "M13 3c-4.97 0 -9 4.03 -9 9H1l3.89 3.89 0.07 0.14L9 12H6c0 -3.87 3.13 -7 7 -7s7 3.13 7 7 -3.13 7 -7 7c-1.93 0 -3.68 -0.79 -4.94 -2.06l-1.42 1.42C8.27 19.99 10.51 21 13 21c4.97 0 9 -4.03 9 -9s-4.03 -9 -9 -9z M12 8v5l4.28 2.54 0.72 -1.21 -3.5 -2.08V8H12z").toNodes(),
        fill = androidx.compose.ui.graphics.SolidColor(Color.Black)).build()
}
