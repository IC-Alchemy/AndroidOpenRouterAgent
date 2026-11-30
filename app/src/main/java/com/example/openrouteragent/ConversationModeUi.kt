package com.example.openrouteragent

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/*
 * Conversation mode on a phone. The desktop app puts two side panels, a limits row and an arcade ENTER button on one
 * wide canvas; here the setup is a single scrolling column, and the topic is written in the same composer that later
 * stops the run. Both phases share the header and the composer, so the mode reads as one screen with two states.
 */

/** The colour that marks one side everywhere it appears: its dot, its replies and its name in the log. */
@Composable
internal fun conversationChannel(side: Int): Color = if (side == 0) MaterialTheme.colorScheme.primary
else MaterialTheme.colorScheme.tertiary

@Composable
internal fun ConversationModeScreen(agent: AgentViewModel, onVoice: () -> Unit) {
    val conversation = agent.conversation
    // The header's clock reads once a second while a run is going, as the main chat's run meter does.
    LaunchedEffect(conversation.running) {
        while (conversation.running && isActive) {
            conversation.refreshElapsed()
            delay(1_000)
        }
    }
    // One step out at a time: a run in progress returns to the setup, and the setup leaves the mode.
    BackHandler(enabled = conversation.isOpen) {
        if (conversation.phase == ConversationPhase.Live) conversation.showSetup() else conversation.close()
    }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            ConversationHeader(agent)
            HorizontalDivider(thickness = StudioHairlineWidth, color = MaterialTheme.colorScheme.outlineVariant)
            if (conversation.phase == ConversationPhase.Live) {
                ConversationTranscript(agent)
            } else {
                ConversationSetup(agent)
            }
            AgentInputBar(
                value = conversation.topic,
                onValueChange = {
                    conversation.topic = it
                    conversation.clearError()
                },
                isRunning = conversation.running,
                isLoading = false,
                error = conversation.error,
                onSend = agent::startConversation,
                onStop = conversation::stop,
                onVoice = onVoice,
                placeholder = "What should they talk about?",
                stopLabel = "Stop conversation",
            )
        }
    }
}

@Composable
private fun ConversationHeader(agent: AgentViewModel) {
    val conversation = agent.conversation
    val live = conversation.phase == ConversationPhase.Live
    Row(
        Modifier.fillMaxWidth().padding(start = 4.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ControlTooltip(if (live) "Conversation setup" else "Back to chat") {
            IconButton(onClick = { if (live) conversation.showSetup() else conversation.close() }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = if (live) "Conversation setup" else "Back to chat")
            }
        }
        Column(Modifier.weight(1f)) {
            Text("Conversation mode", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(conversation.statusText(), style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (live || conversation.running) {
            Spacer(Modifier.width(8.dp))
            Text(conversation.countText(), style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        }
    }
}

/** The setup: one card per side, then the limits. The topic is written in the composer below. */
@Composable
private fun ColumnScope.ConversationSetup(agent: AgentViewModel) {
    val conversation = agent.conversation
    var pickingSide by remember { mutableStateOf<Int?>(null) }
    Column(
        Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Two models take turns on a topic you set. Each side remembers its own replies, and answers the other " +
            "side's last message.", style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        listOf(0, 1).forEach { index ->
            ConversationSideCard(
                side = conversation.sides[index],
                index = index,
                modelName = agent.availableModels.firstOrNull { it.id == conversation.sides[index].modelId }?.name
                    ?: conversation.sides[index].modelId.takeIf { it.isNotBlank() },
                error = conversationSideError(agent.config, conversation.sides[index].modelId),
                onPickModel = { pickingSide = index },
                onBeliefs = { conversation.setBeliefs(index, it) },
            )
        }
        ConversationLimits(conversation)
        Text("Set at least one limit. Each completed reply counts as one turn.", style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (conversation.running) {
            OutlinedButton(onClick = conversation::showConversation, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                SymbolLabel("View conversation", StudioSymbols.Conversation)
            }
        } else {
            Button(onClick = agent::startConversation, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                SymbolLabel("Start conversation", StudioSymbols.Conversation)
            }
        }
    }
    pickingSide?.let { index ->
        ModelPicker(
            models = agent.availableModels,
            selected = agent.availableModels.firstOrNull { it.id == conversation.sides[index].modelId },
            // A conversation doesn't call tools, so models without tool support are useful here.
            requireTools = false,
            loading = agent.catalogLoading,
            error = agent.catalogError ?: agent.selectedCustomModelError,
            onRefresh = { agent.refreshModels() },
            onDismiss = { pickingSide = null },
            title = "Model for LLM ${index + 1}",
            routedPrice = { id -> agent.routedPriceFor(id, agent.config.sdk) },
        ) { chosen ->
            conversation.setModel(index, chosen.id)
            pickingSide = null
        }
    }
}

@Composable
private fun ConversationSideCard(
    side: ConversationSide,
    index: Int,
    modelName: String?,
    error: String?,
    onPickModel: () -> Unit,
    onBeliefs: (String) -> Unit,
) {
    val channel = conversationChannel(index)
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                StudioStatusDot(color = channel, size = 9.dp)
                Spacer(Modifier.width(8.dp))
                Text("LLM ${index + 1}", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            }
            OutlinedButton(onClick = onPickModel, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                shape = RoundedCornerShape(12.dp)) {
                Icon(StudioSymbols.Models, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(modelName ?: "Choose a model", Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            CopyableOutlinedTextField(
                value = side.beliefs,
                onValueChange = onBeliefs,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Beliefs and biases") },
                placeholder = { Text("Optional perspective to argue from") },
                minLines = 2,
                maxLines = 4,
                shape = RoundedCornerShape(12.dp),
            )
            error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
        }
    }
}

@Composable
private fun ConversationLimits(conversation: ConversationModeModel) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        LimitField("Maximum turns", conversation.maxTurnsText, turnLimitError(conversation.maxTurnsText), Modifier.weight(1f)) {
            conversation.maxTurnsText = it
            conversation.clearError()
        }
        LimitField("Maximum seconds", conversation.maxSecondsText,
            secondsLimitError(conversation.maxSecondsText), Modifier.weight(1f)) {
            conversation.maxSecondsText = it
            conversation.clearError()
        }
    }
}

@Composable
private fun LimitField(
    label: String,
    value: String,
    error: String?,
    modifier: Modifier = Modifier,
    onValueChange: (String) -> Unit,
) {
    CopyableOutlinedTextField(
        value = value,
        onValueChange = { typed -> onValueChange(typed.filter(Char::isDigit).take(9)) },
        modifier = modifier,
        label = { Text(label) },
        placeholder = { Text("Optional") },
        supportingText = error?.let { { Text(it) } },
        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = KeyboardType.Number),
        singleLine = true,
        shape = RoundedCornerShape(12.dp),
    )
}

/** The conversation log: one card per reply, then the reply arriving now. */
@Composable
private fun ColumnScope.ConversationTranscript(agent: AgentViewModel) {
    val conversation = agent.conversation
    val entries = conversation.entries
    val waiting = conversation.waitingSide
    val liveText = conversation.liveText
    val renderMarkdown = agent.config.sdk.renderMarkdown
    val listState = rememberLazyListState()
    // Follow the replies, unless the reader has scrolled back through them.
    var following by remember { mutableStateOf(true) }
    val count = entries.size + if (waiting != null) 1 else 0
    LaunchedEffect(count, liveText.length, following) {
        if (following && count > 0) listState.requestScrollToItem(count)
    }
    LaunchedEffect(listState) {
        snapshotFlow { !listState.canScrollForward && !listState.isScrollInProgress }
            .collect { atEnd -> if (atEnd) following = true }
    }
    LaunchedEffect(entries.isEmpty()) { if (entries.isEmpty()) following = true }
    LazyColumn(
        state = listState,
        modifier = Modifier.weight(1f).fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (entries.isEmpty() && waiting == null) {
            item("empty") {
                Text("Nothing yet. Write the topic in the message box below and send to start.",
                    Modifier.padding(vertical = 24.dp, horizontal = 8.dp),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        items(entries, key = { it.turn }) { turn -> ConversationTurnCard(turn, renderMarkdown) }
        waiting?.let { side ->
            item("live") {
                if (liveText.isBlank()) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(4.dp)) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                        Text("LLM ${side + 1} is thinking…", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                } else {
                    ConversationTurnCard(
                        ConversationTurn(side = side, turn = entries.size + 1, text = liveText, model = null,
                            notice = "Writing…"),
                        renderMarkdown,
                    )
                }
            }
        }
        if (!conversation.running && entries.isNotEmpty()) {
            item("hint") {
                Text("Send again to start over with the same setup, or use the arrow to change models or limits.",
                    Modifier.padding(vertical = 8.dp, horizontal = 8.dp), style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** One reply: a coloured edge for its side, the model and turn number, the words, and what they cost. */
@Composable
internal fun ConversationTurnCard(turn: ConversationTurn, renderMarkdown: Boolean) {
    val channel = conversationChannel(turn.side)
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Row(Modifier.height(IntrinsicSize.Min)) {
            Box(Modifier.width(3.dp).fillMaxHeight().background(channel))
            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("LLM ${turn.side + 1}", style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold, color = channel)
                    val model = turn.model?.takeIf { it.isNotBlank() }
                    if (model != null) {
                        Spacer(Modifier.width(8.dp))
                        Text(model, Modifier.weight(1f), style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    } else {
                        // Keeps the turn number at the far end while a reply is still being written.
                        Spacer(Modifier.weight(1f))
                    }
                    Spacer(Modifier.width(8.dp))
                    Text("Turn ${turn.turn}", style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
                ReplyText(turn.text, renderMarkdown)
                turn.notice?.let {
                    Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                turn.usage?.let {
                    Text(replyUsageSummary(it), style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
