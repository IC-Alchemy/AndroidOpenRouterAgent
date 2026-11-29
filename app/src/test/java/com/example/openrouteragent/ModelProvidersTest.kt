package com.example.openrouteragent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelProvidersTest {
    private fun provider(id: String = "ou", key: String = "") =
        ModelProvider(id = id, name = "P", baseUrl = "https://api.x.com/v1", apiKey = key)

    @Test
    fun normalizeBaseUrlStripsTrailingSlashAndRejectsHttp() {
        assertEquals("https://api.x.com/v1", normalizeBaseUrl(" https://api.x.com/v1/ "))
        assertNull(normalizeBaseUrl("http://api.x.com/v1"))
        assertNull(normalizeBaseUrl("https://u:p@h/v1"))
        assertNull(normalizeBaseUrl(""))
    }

    @Test
    fun customModelIdRoundTrips() {
        assertEquals("custom/ou/a/b", customModelId("ou", "a/b"))
        assertEquals("ou" to "a/b", customModelParts("custom/ou/a/b"))
        assertTrue(isCustomModel("custom/ou/a/b"))
        assertFalse(isCustomModel("openai-direct/x"))
        assertFalse(isCustomModel(null))
        assertNull(customModelParts("openai-direct/x"))
        assertNull(customModelParts("custom/ou"))
    }

    @Test
    fun presetsHaveTheDocumentedUrls() {
        val ou = PROVIDER_PRESETS.first { it.name == "OpenUncensored" }
        val ullm = PROVIDER_PRESETS.first { it.name == "UncensoredLLM" }
        assertEquals("https://api.openuncensored.com/v1", ou.baseUrl)
        assertEquals(PriceSource.ModelsList, ou.priceSource)
        assertEquals("https://api.uncensoredllm.ai/v1", ullm.baseUrl)
        assertEquals(PriceSource.ModelsListThenPage, ullm.priceSource)
        assertEquals("https://uncensoredllm.ai/pricing", ullm.pricingPageUrl)
        assertTrue(PROVIDER_PRESETS.all { it.settingsError() == null })
    }

    @Test
    fun settingsErrorRejectsKeyWithSpacesAndDuplicateIds() {
        assertNull(provider(key = "sk-abc").settingsError())
        assertNotNull(provider(key = "sk abc").settingsError())
        assertNotNull(provider(id = "Bad_Id").settingsError())
        assertNotNull(AgentConfig(modelProviders = listOf(provider("a"), provider("a"))).settingsError())
        assertNull(AgentConfig(modelProviders = listOf(provider("a"), provider("b"))).settingsError())
        assertNotNull(AgentConfig(apiKey = "same", modelProviders = listOf(provider(key = "same"))).settingsError())
        assertNotNull(AgentConfig(openAiKey = "same", modelProviders = listOf(provider(key = "same"))).settingsError())
    }

    @Test
    fun providerKeysEncodeAndDecodeByProviderId() {
        val providers = listOf(provider("a", "key-a"), provider("b"), provider("c", "key-c"))
        val raw = encodeProviderKeys(providers)
        assertFalse(raw.contains("\"b\""))
        val decoded = decodeProviderKeys(raw, providers.map { it.copy(apiKey = "") })
        assertEquals(listOf("key-a", "", "key-c"), decoded.map { it.apiKey })
        assertEquals("", encodeProviderKeys(listOf(provider("b"))))
        assertEquals(listOf(provider("b")), decodeProviderKeys("", listOf(provider("b"))))
        assertEquals(listOf(provider("b")), decodeProviderKeys("not json", listOf(provider("b"))))
    }
}
