package com.example.openrouteragent

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/** The saved prompts on screen, kept in step with their file. Every change is written in the background. */
internal class SavedPromptsState(private val store: SavedPromptStore, private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis) {
    var prompts by mutableStateOf(emptyList<SavedPrompt>())
        private set
    var loaded by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    private val writes = Mutex()

    suspend fun load() {
        try {
            prompts = withContext(Dispatchers.IO) { store.load() }
            error = null
        } catch (e: Exception) {
            error = e.message ?: "Couldn't read your saved prompts."
        } finally {
            loaded = true
        }
    }

    private fun change(edit: (List<SavedPrompt>) -> List<SavedPrompt>) {
        val next = try { edit(prompts) } catch (e: IllegalArgumentException) { error = e.message; return }
        prompts = next
        error = null
        scope.launch {
            writes.withLock {
                try {
                    withContext(Dispatchers.IO) { store.save(next) }
                } catch (e: Exception) {
                    error = e.message ?: "Couldn't save your saved prompts."
                }
            }
        }
    }

    fun isSaved(kind: PromptKind, text: String) = SavedPromptList.isSaved(prompts, kind, text)
    fun add(kind: PromptKind, text: String) = change { SavedPromptList.add(it, kind, text, now()).first }
    fun update(id: String, text: String) = change { SavedPromptList.update(it, id, text) }
    fun markUsed(id: String) = change { SavedPromptList.markUsed(it, id, now()) }

    /** Removes [entry] and returns an undo that puts it back. */
    fun remove(entry: SavedPrompt): () -> Unit {
        val index = prompts.indexOfFirst { it.id == entry.id }
        change { SavedPromptList.remove(it, entry.id) }
        return { change { SavedPromptList.restore(it, entry, index) } }
    }
    fun count(kind: PromptKind) = prompts.count { it.kind == kind }
}

@Composable
internal fun rememberSavedPrompts(context: Context = LocalContext.current): SavedPromptsState {
    val scope = rememberCoroutineScope()
    val state = remember {
        SavedPromptsState(SavedPromptStore(File(context.applicationContext.filesDir, "saved_prompts.json")), scope)
    }
    LaunchedEffect(state) { state.load() }
    return state
}

/**
 * Saved prompts in a sheet: Text, Image and Video tabs, a large Save button for the message in the box, search, and the
 * list. Tapping a prompt puts it in the message box ([onUse] with the full new box text) and closes the sheet.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SavedPromptsSheet(
    state: SavedPromptsState,
    message: String,
    initialKind: PromptKind,
    onUse: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var kind by rememberSaveable { mutableStateOf(initialKind) }
    var query by rememberSaveable { mutableStateOf("") }
    var editingId by remember { mutableStateOf<String?>(null) }
    var editText by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf<Pair<String, (() -> Unit)?>?>(null) }
    val canSave = message.isNotBlank() && !state.isSaved(kind, message)
    val shown = SavedPromptList.shown(state.prompts, kind, query)

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.9f).imePadding().padding(horizontal = 20.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Saved prompts", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f).semantics { heading() })
                TextButton(onClick = onDismiss) { Text("Done") }
            }
            Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PromptKind.entries.forEach { option ->
                    val count = state.count(option)
                    FilterChip(
                        selected = kind == option,
                        onClick = { kind = option; editingId = null },
                        label = { Text(if (count > 0) "${option.label} ($count)" else option.label) },
                        leadingIcon = { Icon(option.symbol(), contentDescription = null, Modifier.size(18.dp)) },
                        modifier = Modifier.heightIn(min = 48.dp),
                    )
                }
            }
            // Always in the same place at the top of the sheet, so saving is one tap.
            Button(
                onClick = {
                    state.add(kind, message)
                    notice = "Saved as ${kind.article} ${kind.label.lowercase()} prompt." to null
                },
                enabled = canSave,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(top = 8.dp),
            ) {
                Icon(StudioSymbols.BookmarkAdd, contentDescription = null, Modifier.size(26.dp))
                Spacer(Modifier.width(10.dp))
                Text(when {
                    message.isBlank() -> "Type a message to save it"
                    !canSave -> "This message is saved"
                    else -> "Save this message as ${kind.article} ${kind.label} prompt"
                }, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (state.count(kind) > 3) {
                OutlinedTextField(
                    value = query, onValueChange = { query = it }, singleLine = true,
                    placeholder = { Text("Search ${kind.label.lowercase()} prompts") },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                )
            }
            val currentNotice = notice
            if (currentNotice != null || state.error != null) {
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(state.error ?: currentNotice?.first.orEmpty(), style = MaterialTheme.typography.bodySmall,
                        color = if (state.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f))
                    val undo = currentNotice?.second
                    if (undo != null && state.error == null) TextButton(onClick = { notice = null; undo() }) { Text("Undo") }
                }
            }
            if (state.loaded && shown.isEmpty()) {
                Text(
                    if (state.count(kind) == 0) "No ${kind.label.lowercase()} prompts saved yet. Type one in the message box, " +
                        "open Saved prompts and tap Save." else "No saved prompts match.",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 16.dp),
                )
            }
            LazyColumn(Modifier.fillMaxWidth().weight(1f).padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(shown, key = { it.id }) { entry ->
                    if (editingId == entry.id) {
                        Column(Modifier.fillMaxWidth()) {
                            OutlinedTextField(editText, { editText = it }, modifier = Modifier.fillMaxWidth(), minLines = 2, maxLines = 8,
                                shape = RoundedCornerShape(14.dp), label = { Text("Edit saved prompt") })
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                TextButton(onClick = { editingId = null }) { Text("Cancel") }
                                TextButton(enabled = editText.isNotBlank(), onClick = {
                                    val before = entry.text
                                    state.update(entry.id, editText)
                                    editingId = null
                                    notice = "Saved your changes." to { state.update(entry.id, before) }
                                }) { Text("Save") }
                            }
                        }
                    } else {
                        SavedPromptRow(
                            entry = entry,
                            current = message.isNotBlank() && SavedPromptList.sameText(entry.text, message),
                            onUse = { state.markUsed(entry.id); onUse(entry.text) },
                            onAppend = { state.markUsed(entry.id); onUse(SavedPromptList.appendTo(message, entry.text)) },
                            onEdit = { editingId = entry.id; editText = entry.text },
                            onDelete = { notice = "Deleted the saved prompt." to state.remove(entry) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SavedPromptRow(entry: SavedPrompt, current: Boolean, onUse: () -> Unit, onAppend: () -> Unit,
    onEdit: () -> Unit, onDelete: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = if (current) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                entry.text,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp).clickable(onClickLabel = "Use this prompt", onClick = onUse)
                    .padding(horizontal = 14.dp, vertical = 12.dp),
            )
            Box {
                IconButton(onClick = { menu = true }, modifier = Modifier.size(48.dp)) {
                    Icon(Icons.Default.MoreVert, contentDescription = "More for this prompt")
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Add to the end of the message") },
                        leadingIcon = { Icon(StudioSymbols.BookmarkAdd, null) }, onClick = { menu = false; onAppend() })
                    DropdownMenuItem(text = { Text("Edit") }, leadingIcon = { Icon(Icons.Default.Edit, null) },
                        onClick = { menu = false; onEdit() })
                    DropdownMenuItem(text = { Text("Delete") }, leadingIcon = { Icon(Icons.Default.Delete, null) },
                        onClick = { menu = false; onDelete() })
                }
            }
        }
    }
}

private val PromptKind.article get() = if (this == PromptKind.Image) "an" else "a"

private fun PromptKind.symbol() = when (this) {
    PromptKind.Text -> StudioSymbols.Chat
    PromptKind.Image -> StudioSymbols.Photo
    PromptKind.Video -> StudioSymbols.Video
}
