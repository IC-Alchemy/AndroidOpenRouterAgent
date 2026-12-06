package com.example.openrouteragent

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

internal const val OPENROUTER_ID = "openrouter"

internal data class ChatScope(val provider: String, val account: String) {
    val args get() = arrayOf(provider, account)
}

internal data class ChatProject(val id: String, val name: String)
/**
 * A chat's line in the history list, read from the index columns of `chats` without loading its messages.
 * [firstPrompt] is the start of the prompt that began the chat; [createdAt] is when it began.
 */
internal data class SavedChat(
    val id: String, val title: String, val projectId: String?, val updatedAt: Long,
    val firstPrompt: String = "", val createdAt: Long = updatedAt,
)

/** How a chat got its title: from its first prompt (until a generated title replaces it), generated, or typed. */
internal object TitleSource {
    const val PROMPT = "prompt"
    const val AI = "ai"
    const val USER = "user"
}

/** How much of the first prompt the history list keeps beside each chat. */
internal const val PROMPT_PREVIEW_CHARS = 300
/** The whole first prompt saved with each chat, so it stays even when that turn is removed later. */
private const val FIRST_PROMPT_CHARS = 20_000
internal data class ChatLibrary(val chats: List<SavedChat> = emptyList(), val projects: List<ChatProject> = emptyList())

internal class ChatDatabase(context: Context) : SQLiteOpenHelper(
    context, File(context.noBackupFilesDir, "conversations.db").absolutePath, null, 2,
) {
    private val json = Json { ignoreUnknownKeys = true }

    override fun onConfigure(db: SQLiteDatabase) = db.setForeignKeyConstraintsEnabled(true)

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE projects (id TEXT PRIMARY KEY NOT NULL, name TEXT NOT NULL)")
        db.execSQL("""CREATE TABLE chats (
            id TEXT PRIMARY KEY NOT NULL, provider TEXT NOT NULL, account TEXT NOT NULL, title TEXT NOT NULL,
            project_id TEXT REFERENCES projects(id) ON DELETE SET NULL, updated_at INTEGER NOT NULL,
            created_at INTEGER NOT NULL DEFAULT 0, first_prompt TEXT NOT NULL DEFAULT '',
            prompt_preview TEXT NOT NULL DEFAULT '', title_source TEXT NOT NULL DEFAULT ''
        )""")
        db.execSQL("""CREATE TABLE legacy_chats (
            provider TEXT NOT NULL, account TEXT NOT NULL, PRIMARY KEY(provider, account)
        )""")
        db.execSQL("CREATE INDEX chats_scope ON chats(provider, account, updated_at DESC)")
        db.execSQL("""CREATE TABLE chat_parts (
            chat_id TEXT NOT NULL REFERENCES chats(id) ON DELETE CASCADE, part INTEGER NOT NULL, bytes BLOB NOT NULL,
            PRIMARY KEY(chat_id, part)
        )""")
        db.execSQL("""CREATE TABLE active_chats (
            provider TEXT NOT NULL, account TEXT NOT NULL, chat_id TEXT NOT NULL REFERENCES chats(id) ON DELETE CASCADE,
            PRIMARY KEY(provider, account)
        )""")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            // Version 2 keeps each chat's first prompt, a preview of it, when it began and where its title came from.
            db.execSQL("ALTER TABLE chats ADD COLUMN created_at INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE chats ADD COLUMN first_prompt TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE chats ADD COLUMN prompt_preview TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE chats ADD COLUMN title_source TEXT NOT NULL DEFAULT ''")
            val ids = db.rawQuery("SELECT id FROM chats", null).use { rows ->
                buildList { while (rows.moveToNext()) add(rows.getString(0)) }
            }
            for (id in ids) {
                val prompt = runCatching { db.readChat(id)?.let(::firstPromptOf) }.getOrNull().orEmpty()
                db.execSQL("UPDATE chats SET created_at=updated_at, first_prompt=?, prompt_preview=? WHERE id=?",
                    arrayOf(prompt.take(FIRST_PROMPT_CHARS), promptPreview(prompt), id))
            }
        }
        if (oldVersion > newVersion) error("Unsupported chat database upgrade from $oldVersion to $newVersion.")
    }

    fun library(scope: ChatScope): ChatLibrary {
        val db = readableDatabase
        // The index columns only: a list of hundreds of chats never reads their messages.
        val chats = db.rawQuery(
            """SELECT id,title,project_id,updated_at,prompt_preview,created_at FROM chats
            WHERE provider=? AND account=? ORDER BY updated_at DESC,id""",
            scope.args,
        ).use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    val updated = rows.getLong(3)
                    add(SavedChat(rows.getString(0), rows.getString(1), rows.getString(2), updated,
                        rows.getString(4).orEmpty(), rows.getLong(5).takeIf { it > 0 } ?: updated))
                }
            }
        }
        val projects = db.rawQuery("SELECT id,name FROM projects ORDER BY name COLLATE NOCASE,id", null).use { rows ->
            buildList { while (rows.moveToNext()) add(ChatProject(rows.getString(0), rows.getString(1))) }
        }
        return ChatLibrary(chats, projects)
    }

    fun importLegacy(scope: ChatScope, read: () -> Workspace?): Boolean = transaction {
        val alreadyImported = rawQuery("SELECT 1 FROM legacy_chats WHERE provider=? AND account=?", scope.args).use {
            it.moveToFirst()
        }
        if (alreadyImported) return@transaction false
        val old = read() ?: return@transaction false
        if (old.accountTag != scope.account) return@transaction false
        if (old.messages.isNotEmpty() || old.containerId != null || old.sdkHistory != null) save(scope, old)
        insertOrThrow("legacy_chats", null, ContentValues().apply {
            put("provider", scope.provider)
            put("account", scope.account)
        })
        true
    }

    fun active(scope: ChatScope): Workspace? = transaction {
        val id = rawQuery("SELECT chat_id FROM active_chats WHERE provider=? AND account=?", scope.args).use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: rawQuery("SELECT id FROM chats WHERE provider=? AND account=? ORDER BY updated_at DESC,id LIMIT 1",
            scope.args).use { if (it.moveToFirst()) it.getString(0) else null }
        id?.let { loadChat(scope, it) }
    }

    fun open(scope: ChatScope, id: String): Workspace = transaction {
        requireNotNull(loadChat(scope, id)) { "This chat is unavailable." }.also { setActive(scope, id) }
    }

    /**
     * Saves a chat. Returns the prompt to ask for a short title with when this save gave the chat its first title from
     * a typed prompt, or null.
     */
    fun save(scope: ChatScope, workspace: Workspace, projectId: String? = null): String? {
        require(scope.account == workspace.accountTag)
        val bytes = json.encodeToString(Workspace.serializer(), workspace).toByteArray()
        return transaction {
            val current = rawQuery("SELECT title,first_prompt FROM chats WHERE provider=? AND account=? AND id=?",
                scope.args + workspace.id).use { if (it.moveToFirst()) it.getString(0) to it.getString(1) else null }
            val currentTitle = current?.first
            val title = chatTitle(workspace)
            val prompt = firstPromptOf(workspace)
            val now = System.currentTimeMillis()
            val titled = (currentTitle == null || currentTitle.isEmpty()) && title.isNotEmpty()
            val metadata = ContentValues().apply {
                put("updated_at", now)
                if (currentTitle == null || currentTitle.isEmpty() && title.isNotEmpty()) put("title", title)
                if (titled) put("title_source", TitleSource.PROMPT)
                // The prompt that started the chat is kept once, even if that turn is removed later.
                if (current?.second.isNullOrEmpty() && prompt.isNotEmpty()) {
                    put("first_prompt", prompt.take(FIRST_PROMPT_CHARS))
                    put("prompt_preview", promptPreview(prompt))
                }
            }
            if (currentTitle == null) {
                metadata.put("created_at", now)
                metadata.put("id", workspace.id)
                metadata.put("provider", scope.provider)
                metadata.put("account", scope.account)
                metadata.put("project_id", projectId)
                insertOrThrow("chats", null, metadata)
            } else {
                update("chats", metadata, "provider=? AND account=? AND id=?", scope.args + workspace.id)
            }
            // CursorWindow cannot return a row larger than its buffer. Large SDK histories span rows.
            delete("chat_parts", "chat_id=?", arrayOf(workspace.id))
            for ((part, offset) in (0 until bytes.size step 262_144).withIndex()) {
                insertOrThrow("chat_parts", null, ContentValues().apply {
                    put("chat_id", workspace.id)
                    put("part", part)
                    put("bytes", bytes.copyOfRange(offset, minOf(offset + 262_144, bytes.size)))
                })
            }
            setActive(scope, workspace.id)
            typedPrompt(workspace).takeIf { titled && it.isNotEmpty() }
        }
    }

    /**
     * Saves a generated title, but only over the stand-in title made from the first prompt: a chat the user renamed,
     * or one that already has a generated title, keeps its own. Doesn't change when the chat was last used.
     */
    fun retitle(scope: ChatScope, id: String, title: String): Boolean {
        val clean = title.replace(Regex("\\s+"), " ").trim().take(80)
        if (clean.isEmpty()) return false
        return writableDatabase.update("chats", ContentValues().apply {
            put("title", clean)
            put("title_source", TitleSource.AI)
        }, "provider=? AND account=? AND id=? AND title_source=?", scope.args + id + TitleSource.PROMPT) == 1
    }

    fun renameChat(scope: ChatScope, id: String, name: String) = editChat(scope, id, ContentValues().apply {
        put("title", libraryName(name))
        put("title_source", TitleSource.USER)
    })

    fun moveChat(scope: ChatScope, id: String, projectId: String?) = editChat(scope, id, ContentValues().apply {
        put("project_id", projectId)
    })

    fun deleteChat(scope: ChatScope, id: String) {
        writableDatabase.delete("chats", "provider=? AND account=? AND id=?", scope.args + id)
    }

    fun addProject(name: String, id: String = UUID.randomUUID().toString()) {
        writableDatabase.insertOrThrow("projects", null, ContentValues().apply {
            put("id", id)
            put("name", libraryName(name))
        })
    }

    fun renameProject(id: String, name: String) {
        writableDatabase.update("projects", ContentValues().apply { put("name", libraryName(name)) }, "id=?", arrayOf(id))
    }

    fun deleteProject(id: String) {
        writableDatabase.delete("projects", "id=?", arrayOf(id))
    }

    private fun editChat(scope: ChatScope, id: String, changes: ContentValues) {
        check(writableDatabase.update("chats", changes, "provider=? AND account=? AND id=?", scope.args + id) == 1)
    }

    /** A chat's saved workspace by id alone, for the version 2 upgrade. */
    private fun SQLiteDatabase.readChat(id: String): Workspace? {
        val bytes = ByteArrayOutputStream()
        rawQuery("SELECT bytes FROM chat_parts WHERE chat_id=? ORDER BY part", arrayOf(id)).use { rows ->
            while (rows.moveToNext()) bytes.write(rows.getBlob(0))
        }
        if (bytes.size() == 0) return null
        return json.decodeFromString<Workspace>(bytes.toString(Charsets.UTF_8.name()))
    }

    private fun SQLiteDatabase.loadChat(scope: ChatScope, id: String): Workspace? {
        val bytes = ByteArrayOutputStream()
        rawQuery("""SELECT p.bytes FROM chat_parts p JOIN chats c ON c.id=p.chat_id
            WHERE c.provider=? AND c.account=? AND c.id=? ORDER BY p.part""", scope.args + id).use { rows ->
            while (rows.moveToNext()) bytes.write(rows.getBlob(0))
        }
        if (bytes.size() == 0) return null
        return json.decodeFromString<Workspace>(bytes.toString(Charsets.UTF_8.name()))
    }

    private fun SQLiteDatabase.setActive(scope: ChatScope, id: String) {
        insertWithOnConflict("active_chats", null, ContentValues().apply {
            put("provider", scope.provider)
            put("account", scope.account)
            put("chat_id", id)
        }, SQLiteDatabase.CONFLICT_REPLACE).also { check(it != -1L) }
    }

    private inline fun <T> transaction(block: SQLiteDatabase.() -> T): T {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val result = db.block()
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }
}

internal fun chatTitle(workspace: Workspace): String = workspace.messages.firstOrNull { it.isUser && it.text.isNotBlank() }
    ?.text.orEmpty().ifBlank { workspace.interruptedTurn?.prompt.orEmpty() }
    .ifBlank { workspace.messages.firstOrNull { it.isUser && it.media.isNotEmpty() }?.media?.first()?.name.orEmpty() }.trim().replace(Regex("\\s+"), " ").take(80)

/** The text of the chat's first typed message (or the prompt of a turn still running), trimmed; "" without one. */
internal fun typedPrompt(workspace: Workspace): String =
    workspace.messages.firstOrNull { it.isUser && it.text.isNotBlank() }?.text?.trim()
        ?: workspace.interruptedTurn?.prompt?.trim().orEmpty()

/** The prompt that started a chat: its first typed message, else the name of the first file sent. */
internal fun firstPromptOf(workspace: Workspace): String = typedPrompt(workspace)
    .ifBlank { workspace.messages.firstOrNull { it.isUser && it.media.isNotEmpty() }?.media?.first()?.name.orEmpty().trim() }

/** One line of a prompt for the history list. */
internal fun promptPreview(prompt: String): String = prompt.replace(Regex("\\s+"), " ").trim().take(PROMPT_PREVIEW_CHARS)

internal fun libraryName(input: String): String = input.trim().also {
    require(it.isNotEmpty() && it.length <= 80) { "Enter a name between 1 and 80 characters." }
}
