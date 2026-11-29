package com.example.openrouteragent

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * The one line over everything a reply did besides its text, such as "Reasoning · 3 tool calls · 10 sandbox runs ·
 * 19 sources · 4 searches". Null when there is nothing to show.
 */
internal fun replyDetailsSummary(
    reasoning: Boolean,
    toolCalls: Int,
    shellSteps: List<ShellExecutionStep>,
    sourceCount: Int,
    queryCount: Int,
): String? = listOfNotNull(
    "Reasoning".takeIf { reasoning },
    when (toolCalls) { 0 -> null; 1 -> "1 tool call"; else -> "$toolCalls tool calls" },
    shellSteps.takeIf { it.isNotEmpty() }?.let(::sandboxRunsSummary),
    sourcesSummary(sourceCount, queryCount).takeIf { sourceCount > 0 || queryCount > 0 },
).joinToString(" · ").ifEmpty { null }

/**
 * A reply's reasoning, tool activity, sandbox runs and sources folded into a single row, so however much the agent
 * did, the reply's text keeps the screen. Opening it shows each part.
 */
@Composable
internal fun ReplyDetailsDisclosure(
    entry: ChatEntry,
    showReasoning: Boolean,
    onFileClick: (containerId: String, fileRef: ContainerFileRef) -> Unit,
    modifier: Modifier = Modifier,
) {
    val reasoning = entry.reasoningSummary?.takeIf { showReasoning && it.isNotBlank() }
    val summary = replyDetailsSummary(reasoning != null, entry.toolActivity.size, entry.shellSteps,
        entry.citations.size, entry.searchQueries.size) ?: return
    var expanded by rememberSaveable(entry.id) { mutableStateOf(false) }
    val railColor = MaterialTheme.colorScheme.secondary
    // Draws its rail instead of sizing it with intrinsics: sandbox cards hold a LazyRow of files, and lazy lists can't
    // be measured that way.
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(StudioHairlineWidth, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            Modifier.fillMaxWidth()
                .drawBehind { drawRect(railColor, size = Size(2.5.dp.toPx(), size.height)) }
                .padding(start = 12.5.dp, end = 10.dp, top = 2.dp, bottom = 2.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp)
                    .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" }
                    .clickable(role = Role.Button, onClickLabel = if (expanded) "Hide details" else "Show details") {
                        expanded = !expanded
                    },
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(StudioSymbols.Activity, contentDescription = null, modifier = Modifier.size(15.dp), tint = railColor)
                Text(summary, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold,
                    maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Icon(if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                    contentDescription = null, modifier = Modifier.size(18.dp))
            }
            AnimatedVisibility(visible = expanded) {
                Column(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    reasoning?.let { CollapsibleReasoningBox(it) }
                    entry.toolActivity.forEach { ToolActivityRow(it) }
                    entry.shellSteps.forEachIndexed { index, step ->
                        SandboxTerminalCard(stepIndex = index + 1, step = step, onFileClick = onFileClick)
                    }
                    if (entry.citations.isNotEmpty() || entry.searchQueries.isNotEmpty()) {
                        Column(Modifier.fillMaxWidth()) {
                            entry.searchQueries.forEach { query ->
                                CopyableText(
                                    "Searched: $query",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(vertical = 2.dp),
                                )
                            }
                            SourceLinks(entry.citations)
                        }
                    }
                }
            }
        }
    }
}
