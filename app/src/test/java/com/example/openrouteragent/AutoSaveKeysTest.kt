package com.example.openrouteragent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoSaveKeysTest {
    private val openRouterKey = "sk-or-v1-0123456789abcdef"
    private val saved = ConnectionFields(openRouterKey, "", emptyList(), "", "")

    @Test
    fun pastedKeysLoseSpacesAndLineBreaks() {
        assertEquals(openRouterKey, cleanKey(" $openRouterKey\n"))
        assertTrue(looksLikePaste("", openRouterKey))
        assertFalse(looksLikePaste("sk-or-v1-0", "sk-or-v1-01"))
    }

    @Test
    fun onlyWholeKeysSaveOnTheirOwn() {
        assertTrue(keyLooksComplete(openRouterKey, KeyKind.OpenRouter))
        assertFalse(keyLooksComplete("sk-or-v1-01", KeyKind.OpenRouter))
        assertFalse(keyLooksComplete("sk-proj-0123456789abcdef", KeyKind.OpenRouter))
        assertTrue(keyLooksComplete("sk-proj-0123456789abcdef", KeyKind.OpenAi))
        assertFalse(keyLooksComplete("", KeyKind.Other))
        assertTrue(keyLooksComplete("token-123", KeyKind.Other))
    }

    @Test
    fun aHalfTypedOrClearedKeyNeverReplacesTheSavedOne() {
        assertNull(autoSaveFields(saved, saved.copy(apiKey = "sk-or-v1-01")))
        assertNull(autoSaveFields(saved, saved.copy(apiKey = "")))
        assertNull(autoSaveFields(saved, saved.copy(apiKey = "$openRouterKey\n")))
        val next = "sk-or-v1-fedcba9876543210"
        assertEquals(next, autoSaveFields(saved, saved.copy(apiKey = next))?.apiKey)
    }

    @Test
    fun eachCompleteFieldSavesWhileHalfTypedOnesWait() {
        val result = autoSaveFields(saved, saved.copy(apiKey = "sk-or-v1-01", openAiKey = "sk-proj-0123456789abcdef"))
        assertEquals(openRouterKey, result?.apiKey)
        assertEquals("sk-proj-0123456789abcdef", result?.openAiKey)
    }

    @Test
    fun mcpAddressSavesOnlyWhenItIsAWholeHttpsAddress() {
        assertNull(autoSaveFields(saved, saved.copy(mcpUrl = "https://exam")))
        assertNull(autoSaveFields(saved, saved.copy(mcpUrl = "http://example.com/mcp")))
        assertEquals("https://example.com/mcp", autoSaveFields(saved, saved.copy(mcpUrl = " https://example.com/mcp "))?.mcpUrl)
        assertNull(autoSaveFields(saved, saved.copy(mcpToken = "token-123")))
    }

    @Test
    fun onlyChangedFieldsGoOntoTheCurrentSettings() {
        val current = AgentConfig(apiKey = "sk-or-v1-savedelsewhere0", openAiKey = "sk-current-openai-key-0", model = "m")
        val next = saved.copy(openAiKey = "sk-proj-0123456789abcdef")
        val merged = next.changesOnto(current, saved)
        assertEquals("sk-or-v1-savedelsewhere0", merged.apiKey)
        assertEquals("sk-proj-0123456789abcdef", merged.openAiKey)
        assertEquals("m", merged.model)
    }
}
