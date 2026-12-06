package com.example.openrouteragent

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import java.io.File

@Composable
internal fun UserMessageBubble(
    text: String,
    media: List<ChatMedia> = emptyList(),
    mediaFile: (ChatMedia) -> java.io.File? = { null },
    /** The skill the message was sent with, shown as a small label above it. */
    skill: String? = null,
    images: List<ChatImage> = emptyList(),
    imageStore: ChatImageStore? = null,
    onOpenMedia: (ChatMedia) -> Unit = {},
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(start = 32.dp),
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (skill != null) Surface(
            shape = RoundedCornerShape(8.dp),
            color = MaterialTheme.colorScheme.secondaryContainer,
            modifier = Modifier.semantics { contentDescription = "Sent with the $skill skill" },
        ) {
            Text("/$skill", style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp))
        }
        MediaStrip(media, mediaFile, onOpenMedia, size = 96.dp)
        if (imageStore != null && images.isNotEmpty()) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(images, key = { it.id }) { image ->
                    Box(Modifier.width(112.dp)) { ChatImageTile(image, imageStore, allowExport = false) }
                }
            }
        }
        if (text.isNotBlank()) Surface(
            shape = RoundedCornerShape(16.dp, 16.dp, 4.dp, 16.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            border = BorderStroke(StudioHairlineWidth, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
            modifier = Modifier.widthIn(max = 560.dp),
        ) {
            CopyableText(
                text = text,
                color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            )
        }
    }
}

internal fun agentResponseReportContentColor(
    isWarningCard: Boolean,
    colors: androidx.compose.material3.ColorScheme,
): Color = if (isWarningCard) colors.onErrorContainer else colors.primary

/**
 * The card every agent reply is drawn in: one line of facts over the reply's text, with everything the run did folded
 * behind Details. A saved reply and a streaming one differ only in what they put inside.
 */
@Composable
internal fun ReplyCard(
    facts: List<ReplyHeaderFact>,
    containerColor: Color,
    borderColor: Color,
    expanded: Boolean,
    onToggleDetails: () -> Unit,
    modifier: Modifier = Modifier,
    dotColor: Color? = null,
    onCopy: (() -> Unit)? = null,
    text: @Composable ColumnScope.() -> Unit,
    details: @Composable ColumnScope.() -> Unit,
) {
    val motion = MaterialTheme.motionScheme
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = containerColor),
        border = BorderStroke(StudioHairlineWidth, borderColor),
    ) {
        Column(
            modifier = Modifier.padding(start = StudioSpacing.md, end = StudioSpacing.xs, top = StudioSpacing.xs,
                bottom = StudioSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(StudioSpacing.sm),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (dotColor != null) StudioStatusDot(dotColor, modifier = Modifier.padding(start = 4.dp))
                ReplyHeaderFacts(facts, containerColor, Modifier.weight(1f))
                onCopy?.let { SymbolAction("Copy reply", StudioSymbols.Copy, onClick = it) }
                DetailsToggle(expanded, onToggleDetails)
            }
            text()
            AnimatedVisibility(
                visible = expanded,
                enter = fadeIn(motion.defaultEffectsSpec()) + expandVertically(motion.defaultSpatialSpec()),
                exit = fadeOut(motion.defaultEffectsSpec()) + shrinkVertically(motion.defaultSpatialSpec()),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = StudioSpacing.xs),
                    verticalArrangement = Arrangement.spacedBy(StudioSpacing.sm),
                    content = details,
                )
            }
        }
    }
}

/**
 * The chosen facts on one line that swipes sideways, so a header with every field on stays one line tall. The right
 * edge fades while there is more to scroll to. A screen reader reads the whole line as one sentence.
 */
@Composable
private fun ReplyHeaderFacts(facts: List<ReplyHeaderFact>, fadeColor: Color, modifier: Modifier = Modifier) {
    if (facts.isEmpty()) {
        Spacer(modifier)
        return
    }
    val scroll = rememberScrollState()
    Box(modifier) {
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(scroll)
                .semantics(mergeDescendants = true) { contentDescription = facts.spokenSummary() },
            horizontalArrangement = Arrangement.spacedBy(StudioSpacing.md),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            facts.forEach { fact ->
                Text(
                    fact.text,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
        if (scroll.canScrollForward) {
            Box(
                Modifier.align(Alignment.CenterEnd).width(20.dp).fillMaxHeight()
                    .background(Brush.horizontalGradient(listOf(Color.Transparent, fadeColor))),
            )
        }
    }
}

@Composable
private fun DetailsToggle(expanded: Boolean, onToggle: () -> Unit) {
    Row(
        modifier = Modifier.heightIn(min = 48.dp)
            .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" }
            .clickable(role = Role.Button, onClickLabel = if (expanded) "Hide details" else "Show details") { onToggle() }
            .padding(horizontal = StudioSpacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text("Details", style = MaterialTheme.typography.labelMedium)
        Icon(
            imageVector = if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
        )
    }
}

@Composable
internal fun AgentResponseCard(
    entry: ChatEntry,
    onCopyText: (String) -> Unit,
    onFileClick: (containerId: String, fileRef: ContainerFileRef) -> Unit,
    showReasoning: Boolean = true,
    renderMarkdown: Boolean = true,
    onReport: () -> Unit = {},
    mediaFile: (ChatMedia) -> File? = { null },
    onOpenMedia: (ChatMedia) -> Unit = {},
    speaking: Boolean = false,
    onSpeak: (() -> Unit)? = null,
    headerFields: List<String> = DEFAULT_REPLY_HEADER_FIELDS,
    imageStore: ChatImageStore? = null,
) {
    val colors = MaterialTheme.colorScheme
    val isWarningCard = entry.isError || entry.isModerated
    var expanded by rememberSaveable(entry.id) { mutableStateOf(false) }
    val facts = remember(entry, headerFields) { replyHeaderFacts(entry).selectedFields(headerFields) }
    val copy: (() -> Unit)? = if (isWarningCard) null else { { onCopyText(entry.text) } }
    ReplyCard(
        facts = facts,
        dotColor = if (isWarningCard) colors.error else null,
        containerColor = if (isWarningCard) colors.errorContainer else colors.surfaceContainerLow,
        borderColor = if (isWarningCard) colors.error else colors.outlineVariant,
        expanded = expanded,
        onToggleDetails = { expanded = !expanded },
        onCopy = copy,
        text = {
            // Errors and moderation notices come from the app, not the model, so they stay plain text.
            if (entry.text.isNotBlank() && renderMarkdown && !isWarningCard) {
                MarkdownText(entry.text, style = MaterialTheme.typography.bodyLarge, color = colors.onSurface)
            } else if (entry.text.isNotBlank()) {
                CopyableText(
                    text = entry.text,
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (isWarningCard) colors.onErrorContainer else colors.onSurface,
                )
            }
            if (entry.media.isNotEmpty() && !isWarningCard) GeneratedImages(entry.media, mediaFile, onOpenMedia)
            if (imageStore != null) entry.images.forEach { ChatImageTile(it, imageStore, allowExport = true) }
            entry.notice?.let {
                CopyableText(it, style = MaterialTheme.typography.bodySmall, color = colors.tertiary)
            }
        },
        details = {
            ReplyDetailsContent(entry, showReasoning, onFileClick)
            replyUsageDetails(entry.modelUsed, entry.usage, entry.tokensPerSecond).forEach { line ->
                CopyableText(
                    line,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    color = colors.onSurfaceVariant,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (!isWarningCard && onSpeak != null) {
                    SymbolAction(
                        label = if (speaking) "Stop reading" else "Read aloud",
                        icon = if (speaking) Icons.Default.Close else StudioSymbols.Speaker,
                        onClick = onSpeak,
                    )
                }
                SymbolAction(
                    label = "Report",
                    icon = Icons.Default.Warning,
                    onClick = onReport,
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = agentResponseReportContentColor(isWarningCard, colors),
                    ),
                )
            }
        },
    )
}

@Composable
internal fun CollapsibleReasoningBox(summary: String) {
    StudioRailBlock(railColor = MaterialTheme.colorScheme.primary, modifier = Modifier.fillMaxWidth()) {
        StudioDisclosure(
            key = "reasoning",
            showLabel = "Show reasoning",
            hideLabel = "Hide reasoning",
            header = { Text("Reasoning", style = MaterialTheme.typography.labelMedium) },
        ) {
            CopyableText(
                text = summary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
