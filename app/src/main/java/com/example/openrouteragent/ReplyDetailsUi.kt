package com.example.openrouteragent

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * Everything a saved reply did besides its text, each part folded into its own row so opening Details never turns into
 * a wall. A part with nothing in it is left out.
 */
@Composable
internal fun ReplyDetailsContent(
    entry: ChatEntry,
    showReasoning: Boolean,
    onFileClick: (containerId: String, fileRef: ContainerFileRef) -> Unit,
) {
    entry.reasoningSummary?.takeIf { showReasoning && it.isNotBlank() }?.let { CollapsibleReasoningBox(it) }
    if (entry.toolActivity.isNotEmpty()) {
        StudioDisclosure(
            key = "${entry.id} tools",
            showLabel = "Show tool calls",
            hideLabel = "Hide tool calls",
            header = { Text(toolCallsSummary(entry.toolActivity.size), style = MaterialTheme.typography.labelMedium) },
        ) {
            entry.toolActivity.forEach { ToolActivityRow(it) }
        }
    }
    if (entry.shellSteps.isNotEmpty()) {
        StudioDisclosure(
            key = "${entry.id} sandbox",
            showLabel = "Show sandbox runs",
            hideLabel = "Hide sandbox runs",
            header = { Text(sandboxRunsSummary(entry.shellSteps), style = MaterialTheme.typography.labelMedium) },
        ) {
            entry.shellSteps.forEachIndexed { index, step ->
                SandboxTerminalCard(stepIndex = index + 1, step = step, onFileClick = onFileClick)
            }
        }
    }
    if (entry.citations.isNotEmpty() || entry.searchQueries.isNotEmpty()) {
        StudioDisclosure(
            key = "${entry.id} sources",
            showLabel = "Show sources",
            hideLabel = "Hide sources",
            header = {
                Text(sourcesSummary(entry.citations.size, entry.searchQueries.size),
                    style = MaterialTheme.typography.labelMedium)
            },
        ) {
            entry.searchQueries.forEach { query ->
                CopyableText(
                    "Searched: $query",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                )
            }
            SourceLinks(entry.citations)
        }
    }
}

/** "1 tool call" or "3 tool calls": the label of a reply's folded tool activity. */
internal fun toolCallsSummary(count: Int): String = if (count == 1) "1 tool call" else "$count tool calls"
