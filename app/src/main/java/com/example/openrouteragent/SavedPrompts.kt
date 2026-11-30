package com.example.openrouteragent

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.util.UUID

/*
 * Saved prompts: text the user keeps to send again. Each is filed as a Text, Image or Video prompt so the three kinds
 * stay apart, as in the Windows app. Picking one puts it in the message box; nothing is sent until the user sends.
 */

@Serializable
internal enum class PromptKind(val label: String) { Text("Text"), Image("Image"), Video("Video") }

@Serializable
internal data class SavedPrompt(
    val id: String,
    val kind: PromptKind = PromptKind.Text,
    val text: String,
    val createdAt: Long = 0,
    val lastUsedAt: Long = 0,
    val uses: Int = 0,
)

@Serializable
private data class SavedPromptFile(val version: Int = 1, val prompts: List<SavedPrompt> = emptyList())

internal object SavedPromptList {
    const val MAX_CHARS = 8000

    /** Same text for saving purposes: case and runs of spaces or new lines are ignored, as in the Windows library. */
    fun sameText(a: String, b: String): Boolean = normal(a) == normal(b)
    private fun normal(text: String) = text.trim().replace(Regex("\\s+"), " ").lowercase()

    fun isSaved(list: List<SavedPrompt>, kind: PromptKind, text: String): Boolean =
        text.isNotBlank() && list.any { it.kind == kind && sameText(it.text, text) }

    /**
     * Adds [text] as a [kind] prompt. Text already saved as that kind isn't added twice; the existing entry moves to
     * the top instead. Returns the new list and the entry.
     */
    fun add(list: List<SavedPrompt>, kind: PromptKind, text: String, now: Long,
        id: String = UUID.randomUUID().toString()): Pair<List<SavedPrompt>, SavedPrompt> {
        val value = clean(text)
        val existing = list.firstOrNull { it.kind == kind && sameText(it.text, value) }
        if (existing != null) {
            val moved = existing.copy(lastUsedAt = now)
            return list.map { if (it.id == existing.id) moved else it } to moved
        }
        val entry = SavedPrompt(id = id, kind = kind, text = value, createdAt = now, lastUsedAt = now)
        return list + entry to entry
    }

    /** Replaces the text of [id]. Text that matches another saved prompt of the same kind merges the two. */
    fun update(list: List<SavedPrompt>, id: String, text: String): List<SavedPrompt> {
        val entry = list.firstOrNull { it.id == id } ?: return list
        val value = clean(text)
        val twin = list.firstOrNull { it.id != id && it.kind == entry.kind && sameText(it.text, value) }
        if (twin != null) {
            val merged = twin.copy(uses = twin.uses + entry.uses, lastUsedAt = maxOf(twin.lastUsedAt, entry.lastUsedAt))
            return list.filter { it.id != id }.map { if (it.id == twin.id) merged else it }
        }
        return list.map { if (it.id == id) it.copy(text = value) else it }
    }

    fun remove(list: List<SavedPrompt>, id: String): List<SavedPrompt> = list.filter { it.id != id }

    /** Puts a removed prompt back where it was. */
    fun restore(list: List<SavedPrompt>, entry: SavedPrompt, index: Int): List<SavedPrompt> =
        if (list.any { it.id == entry.id }) list
        else list.toMutableList().apply { add(index.coerceIn(0, size), entry) }

    fun markUsed(list: List<SavedPrompt>, id: String, now: Long): List<SavedPrompt> =
        list.map { if (it.id == id) it.copy(uses = it.uses + 1, lastUsedAt = now) else it }

    /** The prompts of [kind] whose text has every word of [query], most recently used first. */
    fun shown(list: List<SavedPrompt>, kind: PromptKind, query: String = ""): List<SavedPrompt> {
        val words = query.lowercase().split(Regex("\\s+")).filter(String::isNotEmpty)
        return list.filter { it.kind == kind && words.all { word -> it.text.lowercase().contains(word) } }
            .sortedByDescending { it.lastUsedAt }
    }

    /** [addition] after what is in the box, as a new paragraph. */
    fun appendTo(before: String, addition: String): String {
        val head = before.trimEnd()
        val tail = addition.trim()
        return when {
            head.isEmpty() -> tail
            tail.isEmpty() -> head
            else -> "$head\n\n$tail"
        }
    }

    private fun clean(text: String): String {
        val value = text.trim()
        require(value.isNotEmpty()) { "Type a prompt first." }
        return value.take(MAX_CHARS)
    }
}

/** Saved prompts in one JSON file. Writes go to a temporary file first, so a crash can't leave half a file. */
internal class SavedPromptStore(private val file: File) {
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }

    fun load(): List<SavedPrompt> = try {
        if (!file.exists()) emptyList()
        else json.decodeFromString<SavedPromptFile>(file.readText()).prompts.filter { it.text.isNotBlank() && it.id.isNotBlank() }
    } catch (e: IOException) {
        throw e
    } catch (e: Exception) {
        // A damaged file starts the list over rather than breaking the message box.
        emptyList()
    }

    fun save(prompts: List<SavedPrompt>) {
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, file.name + ".tmp")
        temp.writeText(json.encodeToString(SavedPromptFile(prompts = prompts)))
        if (!temp.renameTo(file)) {
            file.delete()
            if (!temp.renameTo(file)) throw IOException("Couldn't save your saved prompts.")
        }
    }
}
