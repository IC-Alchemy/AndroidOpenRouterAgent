package com.example.openrouteragent

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Every place the toolbox opens. Each one is its own window over the chat. */
internal enum class HubDestination {
    Tools, Skills, Subagents, MiniApps, Decisions, Workspaces, DeviceFiles, AllWorkspaceFiles, Usage, Keys, Settings,
    Guide, Swarm,
}

internal data class HubTile(
    val destination: HubDestination,
    val label: String,
    val icon: ImageVector,
    val detail: String? = null,
    val enabled: Boolean = true,
)

internal data class HubSection(val title: String, val tiles: List<HubTile>)

/**
 * The toolbox's sections: Agent holds what the agent can use and make, More the other places. Tiles that change
 * settings are off while [canChangeSettings] is false, such as during a run.
 */
internal fun hubSections(
    toolCount: Int,
    skillCount: Int,
    canChangeSettings: Boolean,
    workspaceFiles: Boolean = false,
): List<HubSection> = listOf(
    HubSection("Agent", listOf(
        HubTile(HubDestination.Tools, "Tools", StudioSymbols.Tools, countLabel(toolCount, "custom tool"),
            enabled = canChangeSettings),
        HubTile(HubDestination.Skills, "Skills", StudioSymbols.Skills, countLabel(skillCount, "skill"),
            enabled = canChangeSettings),
        HubTile(HubDestination.Swarm, "Cloud swarm", StudioSymbols.Network),
        HubTile(HubDestination.Subagents, "Subagents", StudioSymbols.Agent, enabled = canChangeSettings),
        HubTile(HubDestination.MiniApps, "Mini apps", StudioSymbols.MiniApps),
        HubTile(HubDestination.Decisions, "Decisions", StudioSymbols.Decisions),
        HubTile(HubDestination.Workspaces, "Workspaces", StudioSymbols.Network, enabled = canChangeSettings),
    )),
    HubSection("More", listOfNotNull(
        HubTile(HubDestination.DeviceFiles, "Device files", StudioSymbols.File),
        HubTile(HubDestination.AllWorkspaceFiles, "All workspace files", StudioSymbols.Workspace).takeIf { workspaceFiles },
        HubTile(HubDestination.Usage, "Usage", StudioSymbols.Usage, enabled = canChangeSettings),
        HubTile(HubDestination.Keys, "API keys", StudioSymbols.Key, enabled = canChangeSettings),
        HubTile(HubDestination.Settings, "Settings", Icons.Default.Settings, enabled = canChangeSettings),
        HubTile(HubDestination.Guide, "App guide", StudioSymbols.Guide),
    )),
)

private fun countLabel(count: Int, noun: String): String = if (count == 1) "1 $noun" else "$count ${noun}s"

/**
 * Tools, skills, subagents, mini apps and the other places, chosen from one screen. Each tile opens its own window.
 * [status] shows this chat's files and what it has on, such as web search or an attached sandbox.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ToolHubSheet(
    sections: List<HubSection>,
    onOpen: (HubDestination) -> Unit,
    onDismiss: () -> Unit,
    status: (@Composable () -> Unit)? = null,
) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp).padding(bottom = 24.dp).navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Tools & apps", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f).semantics { heading() })
                ToolHubHeaderActions()
            }
            status?.let {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("This chat", style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary, modifier = Modifier.semantics { heading() })
                    Box(Modifier.fillMaxWidth()) { it() }
                }
            }
            sections.filter { it.tiles.isNotEmpty() }.forEach { section ->
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(section.title, style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary, modifier = Modifier.semantics { heading() })
                    section.tiles.chunked(HUB_COLUMNS).forEach { row ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            row.forEach { tile ->
                                HubTileCard(tile, Modifier.weight(1f)) { onOpen(tile.destination) }
                            }
                            repeat(HUB_COLUMNS - row.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                }
            }
        }
    }
}

private const val HUB_COLUMNS = 3

@Composable
private fun HubTileCard(tile: HubTile, modifier: Modifier, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Card(
        onClick = onClick,
        enabled = tile.enabled,
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = colors.surfaceContainerLow),
        border = BorderStroke(StudioHairlineWidth, colors.outlineVariant),
    ) {
        Column(
            Modifier.fillMaxWidth().heightIn(min = 96.dp).padding(horizontal = 8.dp, vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
        ) {
            Icon(tile.icon, contentDescription = null, modifier = Modifier.size(26.dp),
                tint = if (tile.enabled) colors.primary else colors.onSurfaceVariant.copy(alpha = 0.5f))
            Text(tile.label, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            tile.detail?.let {
                Text(it, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant,
                    textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
