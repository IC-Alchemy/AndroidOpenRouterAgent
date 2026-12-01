package com.example.openrouteragent

import android.app.Application
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChatDatabaseHistoryTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val config = AgentConfig(apiKey = "history-key")
    private val scope get() = chatScope(config)
    private val file get() = File(app.noBackupFilesDir, "conversations.db")

    @Before
    fun clean() {
        SQLiteDatabase.deleteDatabase(file)
    }

    private fun chat(vararg texts: String) = Workspace(accountTag = workspaceTag(config),
        messages = texts.mapIndexed { i, text -> ChatEntry(isUser = i % 2 == 0, text = text) })

    @Test
    fun everyChatKeepsItsFirstPromptAndAsksForATitleOnce() {
        ChatDatabase(app).use { db ->
            val empty = chat()
            assertNull(db.save(scope, empty))
            val first = empty.copy(messages = chat("Plan a weekend\nin Lisbon").messages)
            assertEquals("Plan a weekend\nin Lisbon", db.save(scope, first))
            assertNull(db.save(scope, first.copy(messages = chat("Plan a weekend\nin Lisbon", "Sure", "More").messages)))
            val saved = db.library(scope).chats.single()
            assertEquals("Plan a weekend in Lisbon", saved.title)
            assertEquals("Plan a weekend in Lisbon", saved.firstPrompt)
            assertTrue(saved.createdAt <= saved.updatedAt)

            assertTrue(db.retitle(scope, first.id, "Lisbon weekend"))
            assertEquals("Lisbon weekend", db.library(scope).chats.single().title)
            assertFalse(db.retitle(scope, first.id, "Second title"))
        }
    }

    @Test
    fun aRenamedChatKeepsItsName() {
        ChatDatabase(app).use { db ->
            val first = chat("help me fix my bike chain")
            db.save(scope, first)
            db.renameChat(scope, first.id, "Bike")
            assertFalse(db.retitle(scope, first.id, "Bike chain repair"))
            assertEquals("Bike", db.library(scope).chats.single().title)
        }
    }

    @Test
    fun chatsSavedBeforeTheUpdateGetTheirFirstPrompt() {
        val old = chat("What should I pack for Iceland?", "Layers.")
        file.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL("CREATE TABLE projects (id TEXT PRIMARY KEY NOT NULL, name TEXT NOT NULL)")
            db.execSQL("""CREATE TABLE chats (
                id TEXT PRIMARY KEY NOT NULL, provider TEXT NOT NULL, account TEXT NOT NULL, title TEXT NOT NULL,
                project_id TEXT REFERENCES projects(id) ON DELETE SET NULL, updated_at INTEGER NOT NULL)""")
            db.execSQL("CREATE TABLE legacy_chats (provider TEXT NOT NULL, account TEXT NOT NULL, PRIMARY KEY(provider, account))")
            db.execSQL("CREATE INDEX chats_scope ON chats(provider, account, updated_at DESC)")
            db.execSQL("""CREATE TABLE chat_parts (chat_id TEXT NOT NULL REFERENCES chats(id) ON DELETE CASCADE,
                part INTEGER NOT NULL, bytes BLOB NOT NULL, PRIMARY KEY(chat_id, part))""")
            db.execSQL("""CREATE TABLE active_chats (provider TEXT NOT NULL, account TEXT NOT NULL,
                chat_id TEXT NOT NULL REFERENCES chats(id) ON DELETE CASCADE, PRIMARY KEY(provider, account))""")
            db.insertOrThrow("chats", null, ContentValues().apply {
                put("id", old.id); put("provider", scope.provider); put("account", scope.account)
                put("title", "Packing"); put("updated_at", 5_000L)
            })
            db.insertOrThrow("chat_parts", null, ContentValues().apply {
                put("chat_id", old.id); put("part", 0)
                put("bytes", Json.encodeToString(Workspace.serializer(), old).toByteArray())
            })
            db.version = 1
        }
        ChatDatabase(app).use { db ->
            val saved = db.library(scope).chats.single()
            assertEquals("Packing", saved.title)
            assertEquals("What should I pack for Iceland?", saved.firstPrompt)
            assertEquals(5_000L, saved.createdAt)
            // An old chat's title may be the user's own, so it isn't replaced.
            assertFalse(db.retitle(scope, old.id, "Iceland packing list"))
            assertEquals(old.messages, db.open(scope, old.id).messages)
        }
    }
}
