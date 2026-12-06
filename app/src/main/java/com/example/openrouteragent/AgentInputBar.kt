package com.example.openrouteragent

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AssistChip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import java.io.File

/** Where a new attachment comes from. */
internal enum class AttachSource { Photos, Camera, Files }

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AgentInputBar(
    value: String,
    onValueChange: (String) -> Unit,
    isRunning: Boolean,
    isLoading: Boolean,
    error: String?,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onVoice: () -> Unit,
    chatMode: Boolean? = null,
    onChatMode: (Boolean) -> Unit = {},
    attachments: List<ChatMedia> = emptyList(),
    mediaFile: (ChatMedia) -> File? = { null },
    onOpenAttachment: (ChatMedia) -> Unit = {},
    onRemoveAttachment: (ChatMedia) -> Unit = {},
    onAttach: ((AttachSource) -> Unit)? = null,
    /** False when the chosen model can't read images, so photo choices are off. */
    canAttachImages: Boolean = true,
    importing: Boolean = false,
    /** Text shown in the empty field. Null picks one from [chatMode]. */
    placeholder: String? = null,
    /** Opens the side conversation from a small button beside the field; null hides the button. */
    onSideConversation: (() -> Unit)? = null,
    /** Shows a dot on the side conversation button: a side reply is running or unread. */
    sideConversationBusy: Boolean = false,
    /**
     * Keeps the field editable while [isRunning], so a slash command such as /btw can be typed during a run. The send
     * button and the keyboard's send key only act then when [sendWhileRunning] is true; otherwise the button stops.
     */
    acceptsInputWhileRunning: Boolean = false,
    sendWhileRunning: Boolean = false,
    stopLabel: String = "Stop reply",
    /** Opens the toolbox: tools, skills, subagents, mini apps and the other places. Null hides the button. */
    onOpenTools: (() -> Unit)? = null,
    /** Opens saved prompts (Text, Image and Video), where the message can be saved or a saved one put back. Null hides it. */
    onSavedPrompts: (() -> Unit)? = null,
    /** Shown as a small number on the saved prompts button. */
    savedPromptCount: Int = 0,
    /** Slash commands listed while a command name is typed. A tap fills it in, or runs one that takes no text. */
    commands: List<SlashCommand> = emptyList(),
    attachedImages: List<ChatImage> = emptyList(),
    generateImage: Boolean = false,
    onAttachImage: (() -> Unit)? = null,
    onRemoveImage: (ChatImage) -> Unit = {},
    onGenerateImage: (() -> Unit)? = null,
) {
    val showLabels = LocalControlLabels.current.visible
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.navigationBarsPadding().imePadding(), horizontalAlignment = Alignment.CenterHorizontally) {
            HorizontalDivider(thickness = StudioHairlineWidth, color = MaterialTheme.colorScheme.outlineVariant)
            if (error != null) {
                CopyableText(
                    error,
                    Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (importing) LinearProgressIndicator(Modifier.widthIn(max = 840.dp).fillMaxWidth().padding(horizontal = 16.dp))
            if (attachments.isNotEmpty()) {
                MediaStrip(attachments, mediaFile, onOpenAttachment,
                    Modifier.widthIn(max = 840.dp).fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 10.dp),
                    size = 56.dp, onRemove = if (isRunning) null else onRemoveAttachment)
            }
            if (!isRunning && (generateImage || attachedImages.isNotEmpty())) {
                LazyRow(Modifier.widthIn(max = 840.dp).fillMaxWidth().padding(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (onAttachImage != null) item {
                        AssistChip(onClick = onAttachImage, enabled = !isLoading && attachedImages.size < MAX_CHAT_IMAGES,
                            label = { Text("Add reference images") })
                    }
                    items(attachedImages, key = { it.id }) { image ->
                        AssistChip(onClick = { onRemoveImage(image) }, enabled = !isLoading,
                            label = { Text(image.name, Modifier.widthIn(max = 130.dp), maxLines = 1,
                                overflow = TextOverflow.Ellipsis) },
                            trailingIcon = { Icon(Icons.Default.Close, "Remove ${image.name}", Modifier.size(16.dp)) })
                    }
                }
            }
            // During a run only the built-in commands work, so skills aren't offered then.
            val suggestions = if (isLoading) emptyList() else SlashCommands.suggest(value,
                if (isRunning) commands.filter { it.action != SlashAction.Skill } else commands)
            if (suggestions.isNotEmpty()) {
                SlashCommandSuggestions(suggestions,
                    Modifier.widthIn(max = 840.dp).fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 8.dp)) {
                    if (it.takesText) onValueChange("/${it.name} ") else {
                        onValueChange("/${it.name}")
                        onSend()
                    }
                }
            }
            Row(
                modifier = Modifier.widthIn(max = 840.dp).fillMaxWidth()
                    .padding(start = 12.dp, end = 12.dp, top = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val sends = !isRunning || sendWhileRunning
                CopyableOutlinedTextField(
                    value = value,
                    onValueChange = onValueChange,
                    placeholder = { Text(placeholder ?: if (generateImage) "Describe the image" else if (chatMode == false) "Message the agent" else "Message") },
                    modifier = Modifier.weight(1f),
                    maxLines = 4,
                    shape = RoundedCornerShape(16.dp),
                    enabled = (!isRunning || acceptsInputWhileRunning) && !isLoading,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = {
                        if (sends && !isLoading && !importing && (value.isNotBlank() ||
                            (!isRunning && !generateImage && (attachments.isNotEmpty() || attachedImages.isNotEmpty())))) onSend()
                    }),
                )
                val action = if (sends) "Send prompt" else stopLabel
                ControlTooltip(action) {
                    FilledIconButton(
                        onClick = if (sends) onSend else onStop,
                        enabled = !sends || (!isLoading && !importing &&
                            (value.isNotBlank() || (!isRunning && !generateImage &&
                                (attachments.isNotEmpty() || attachedImages.isNotEmpty())))),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(if (sends) Icons.AutoMirrored.Filled.Send else StudioSymbols.Stop, action)
                    }
                }
            }
            FlowRow(
                modifier = Modifier.widthIn(max = 840.dp).fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (onGenerateImage != null) {
                    FilterChip(selected = generateImage, enabled = !isLoading && !isRunning,
                        onClick = onGenerateImage, label = { Text("Generate image") },
                        modifier = Modifier.heightIn(min = 48.dp))
                }
                if (chatMode != null) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        listOf(false to "Agent", true to "Chat").forEach { (chat, label) ->
                            val icon = if (chat) StudioSymbols.Chat else StudioSymbols.Agent
                            ControlTooltip(label, enabled = !showLabels) {
                                FilterChip(
                                    selected = chatMode == chat,
                                    onClick = { onChatMode(chat) },
                                    enabled = !isLoading && !isRunning,
                                    label = { SymbolLabel(label, icon) },
                                    modifier = Modifier.heightIn(min = 48.dp),
                                )
                            }
                        }
                    }
                }
                if (onOpenTools != null) {
                    // Stays usable during a run: files and mini apps can be opened while the agent works.
                    ControlTooltip("Tools & apps", enabled = !showLabels) {
                        FilledTonalButton(
                            onClick = onOpenTools,
                            enabled = !isLoading,
                            contentPadding = PaddingValues(horizontal = if (showLabels) 14.dp else 12.dp),
                            modifier = Modifier.heightIn(min = 48.dp).padding(vertical = 4.dp)
                                .semantics { contentDescription = "Tools & apps" },
                        ) {
                            Icon(StudioSymbols.Toolbox, contentDescription = null, modifier = Modifier.size(20.dp))
                            if (showLabels) Text("Tools", modifier = Modifier.padding(start = 6.dp))
                        }
                    }
                }
                if (onAttach != null && !isRunning) {
                    var menu by remember { mutableStateOf(false) }
                    Box {
                        ControlTooltip("Attach") {
                            IconButton(onClick = { menu = true }, enabled = !isLoading && !importing,
                                modifier = Modifier.size(48.dp)) {
                                Icon(StudioSymbols.Attach, contentDescription = "Attach a photo or file")
                            }
                        }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(
                                text = { Text(if (canAttachImages) "Photos" else "Photos (this model can't read images)") },
                                leadingIcon = { Icon(StudioSymbols.Photo, null) },
                                enabled = canAttachImages,
                                onClick = { menu = false; onAttach(AttachSource.Photos) },
                            )
                            DropdownMenuItem(
                                text = { Text("Take a photo") },
                                leadingIcon = { Icon(StudioSymbols.Camera, null) },
                                enabled = canAttachImages,
                                onClick = { menu = false; onAttach(AttachSource.Camera) },
                            )
                            DropdownMenuItem(
                                text = { Text("PDF, audio or text file") },
                                leadingIcon = { Icon(StudioSymbols.File, null) },
                                onClick = { menu = false; onAttach(AttachSource.Files) },
                            )
                        }
                    }
                }
                if (onSavedPrompts != null) {
                    // Stays usable during a run: a saved prompt can be put in the box for the next message.
                    ControlTooltip("Saved prompts") {
                        IconButton(onClick = onSavedPrompts, enabled = !isLoading, modifier = Modifier.size(48.dp)) {
                            Box {
                                Icon(StudioSymbols.Bookmark, contentDescription = if (savedPromptCount > 0)
                                    "Saved prompts, $savedPromptCount saved" else "Saved prompts", modifier = Modifier.size(20.dp))
                                if (savedPromptCount > 0) {
                                    StudioStatusDot(color = MaterialTheme.colorScheme.tertiary, size = 6.dp,
                                        modifier = Modifier.align(Alignment.TopEnd).offset(x = 5.dp, y = (-5).dp))
                                }
                            }
                        }
                    }
                }
                if (onSideConversation != null) {
                    // Stays usable while the main chat runs: the side conversation is separate from it.
                    ControlTooltip("Side conversation") {
                        IconButton(onClick = onSideConversation, enabled = !isLoading, modifier = Modifier.size(48.dp)) {
                            Box {
                                Icon(StudioSymbols.SideConversation, contentDescription = "Side conversation",
                                    modifier = Modifier.size(20.dp))
                                if (sideConversationBusy) {
                                    StudioStatusDot(color = MaterialTheme.colorScheme.primary, size = 6.dp,
                                        modifier = Modifier.align(Alignment.TopEnd).offset(x = 5.dp, y = (-5).dp))
                                }
                            }
                        }
                    }
                }
                if (!isRunning) {
                    ControlTooltip("Speak a message") {
                        IconButton(onClick = onVoice, enabled = !isLoading, modifier = Modifier.size(48.dp)) {
                            Icon(painterResource(R.drawable.ic_mic), contentDescription = "Speak a message")
                        }
                    }
                }
            }
        }
    }
}

/** The commands that match what's typed after "/", one row each with its usage and what it does. */
@Composable
private fun SlashCommandSuggestions(
    commands: List<SlashCommand>,
    modifier: Modifier = Modifier,
    onPick: (SlashCommand) -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(StudioHairlineWidth, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier.semantics { contentDescription = "Slash command suggestions" },
    ) {
        Column(Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState()).padding(vertical = 4.dp)) {
            commands.forEach { command ->
                Column(
                    Modifier.fillMaxWidth().clickable(onClickLabel = if (command.takesText) "Fill in" else "Run") {
                        onPick(command)
                    }.padding(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Text(command.usage, style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary)
                    Text(command.description, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2,
                        overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}
