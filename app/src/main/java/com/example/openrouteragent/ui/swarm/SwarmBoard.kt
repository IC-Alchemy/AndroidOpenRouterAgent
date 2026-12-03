package com.example.openrouteragent.ui.swarm

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Create
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.openrouteragent.MarkdownText
import com.example.openrouteragent.data.swarm.BlackboardItem

/** One blackboard entry: tasks get a check, artifacts a pen; the owner and version sit underneath. */
@Composable internal fun BoardItemRow(item: BlackboardItem, owner: String?, onOpen: () -> Unit) {
    val task = item.kind == "TASK"
    ListItem(
        headlineContent = { Text(item.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = {
            Telemetry(listOfNotNull(if (task) item.status?.lowercase() else "v${item.version}", owner,
                item.content.lineSequence().firstOrNull { it.isNotBlank() }?.take(60)).joinToString(" · "))
        },
        leadingContent = {
            Icon(if (task) Icons.Default.CheckCircle else Icons.Default.Create, null,
                tint = if (task && item.status.equals("done", true)) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary)
        },
        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier.clickable(role = Role.Button, onClickLabel = "Open ${item.title}", onClick = onOpen),
    )
}

/** The full text of a blackboard entry, rendered as Markdown. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun BoardItemSheet(item: BlackboardItem, owner: String?, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 24.dp).navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(item.title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
            Telemetry(listOfNotNull(item.kind.lowercase(), item.status?.lowercase(), "v${item.version}", owner).joinToString(" · "))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Column(Modifier.heightIn(max = 560.dp).verticalScroll(rememberScrollState())) {
                if (item.content.isBlank()) Text("Empty.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                else MarkdownText(item.content)
            }
        }
    }
}
