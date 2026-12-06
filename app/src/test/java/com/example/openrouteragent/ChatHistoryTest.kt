package com.example.openrouteragent

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale

class ChatHistoryTest {
    private val zone: ZoneId = ZoneOffset.UTC
    private val now = at(2026, 11, 30, 15, 0)

    private fun at(year: Int, month: Int, day: Int, hour: Int = 12, minute: Int = 0): Long =
        LocalDateTime.of(year, month, day, hour, minute).atZone(zone).toInstant().toEpochMilli()

    private fun chat(id: String, updated: Long, title: String = id, prompt: String = "") =
        SavedChat(id, title, null, updated, prompt, updated)

    @Test
    fun theDefaultModelIsDeepSeekAndTitlesUseIt() {
        assertEquals("deepseek/deepseek-v4.1-flash-1017", DEFAULT_MODEL)
        assertEquals(DEFAULT_MODEL, AgentConfig().model)
        val body = titleRequest("Plan a weekend in Lisbon")
        assertEquals(DEFAULT_MODEL, body.getString("model"))
        assertFalse(body.getBoolean("stream"))
        assertTrue(body.getJSONArray("messages").getJSONObject(1).getString("content").contains("Lisbon"))
    }

    @Test
    fun chatsAreGroupedByDayThenMonth() {
        val sections = historySections(listOf(
            chat("old", at(2026, 9, 3)),
            chat("today", at(2026, 11, 30, 9)),
            chat("yesterday", at(2026, 11, 29, 23)),
            chat("week", at(2026, 11, 25)),
            chat("october", at(2026, 10, 14)),
            chat("october2", at(2026, 10, 2)),
        ), now, zone, Locale.US)
        assertEquals(listOf("Today", "Yesterday", "Previous 7 days", "October 2026", "September 2026"),
            sections.map { it.label })
        assertEquals(listOf("october", "october2"), sections[3].chats.map { it.id })
    }

    @Test
    fun theTimeShownMatchesHowLongAgoItWas() {
        assertEquals("9:05 AM", historyTime(at(2026, 11, 30, 9, 5), now, zone, Locale.US).replace('\u202f', ' '))
        assertEquals("Wed", historyTime(at(2026, 11, 25), now, zone, Locale.US))
        assertEquals("Oct 14", historyTime(at(2026, 10, 14), now, zone, Locale.US))
        assertEquals("3/1/25", historyTime(at(2025, 3, 1), now, zone, Locale.US))
    }

    @Test
    fun searchLooksAtTitlesAndFirstPromptsForEveryWord() {
        val chats = listOf(
            chat("a", 3, "Lisbon weekend", "Plan a weekend in Lisbon with my sister"),
            chat("b", 2, "Bike chain repair", "my chain keeps slipping on hills"),
            chat("c", 1, "Taxes", ""),
        )
        assertEquals(listOf("a"), searchChats(chats, "sister lisbon").map { it.id })
        assertEquals(listOf("b"), searchChats(chats, "  SLIPPING ").map { it.id })
        assertEquals(chats, searchChats(chats, " "))
        assertTrue(searchChats(chats, "lisbon taxes").isEmpty())
    }

    @Test
    fun hundredsOfChatsGroupQuickly() {
        val many = (0 until 2_000).map { chat("c$it", now - it * 3_600_000L) }
        val started = System.nanoTime()
        val sections = historySections(many, now, zone, Locale.US)
        assertEquals(2_000, sections.sumOf { it.chats.size })
        assertTrue((System.nanoTime() - started) / 1_000_000 < 2_000)
    }

    @Test
    fun theFirstPromptIsTheFirstTypedMessage() {
        val chat = Workspace(messages = listOf(
            ChatEntry(isUser = true, text = "  Plan a\n weekend  "),
            ChatEntry(isUser = false, text = "Sure"),
            ChatEntry(isUser = true, text = "Later message"),
        ))
        assertEquals("Plan a\n weekend", firstPromptOf(chat))
        assertEquals("Plan a weekend", promptPreview(firstPromptOf(chat)))
        assertEquals("Stopped one", firstPromptOf(Workspace(interruptedTurn = InterruptedTurn(" Stopped one ", "", "", ""))))
        assertEquals("", firstPromptOf(Workspace()))
    }
}

class ChatTitlesTest {
    @Test
    fun repliesBecomeOneCleanShortTitle() {
        assertEquals("Fixing a Bike Chain", cleanChatTitle("Title: \"Fixing a Bike Chain.\""))
        assertEquals("Lisbon weekend plan", cleanChatTitle("<think>hmm</think>\n\n**Lisbon weekend plan**\nextra"))
        assertEquals("", cleanChatTitle("   "))
        assertTrue(cleanChatTitle("word ".repeat(40)).length <= MAX_TITLE_LENGTH)
    }

    @Test
    fun theTitleIsReadFromAChatCompletionsReply() {
        val reply = JSONObject().put("choices", org.json.JSONArray().put(JSONObject()
            .put("message", JSONObject().put("role", "assistant").put("content", "Bike chain repair")))).toString()
        assertEquals("Bike chain repair", chatReplyText(reply, "OpenRouter", ""))
        assertThrows(ChatRequestException::class.java) { chatReplyText("not json", "OpenRouter", "") }
        assertThrows(ChatRequestException::class.java) { chatReplyText("""{"choices":[]}""", "OpenRouter", "") }
    }
}
