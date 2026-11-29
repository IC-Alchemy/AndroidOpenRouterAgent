package com.example.openrouteragent

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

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

    @Test
    fun customRunRequiresKeyForTheSelectedProvider() {
        val selected = provider(key = "provider-secret")
        val config = AgentConfig(apiKey = "router-secret", openAiKey = "direct-secret", modelProviders = listOf(selected))
        val id = customModelId(selected.id, "vendor/model")
        assertEquals(selected, config.customProviderForRun(id))
        assertNull(config.customProviderForRun("openai/gpt-4.1"))
        val noKey = config.copy(modelProviders = listOf(selected.copy(apiKey = "")))
        assertEquals("Add your P API key in Settings to use this model.",
            assertThrows(IOException::class.java) { noKey.customProviderForRun(id) }.message)
        val deleted = config.copy(modelProviders = emptyList())
        assertEquals("Add your OpenUncensored API key in Settings to use this model.",
            assertThrows(IOException::class.java) {
                deleted.customProviderForRun(customModelId("openuncensored", "vendor/model"))
            }.message)
    }

    @Test
    fun customRuntimeOptionsKeepLocalFunctionsAndOmitHostedToolsAndKeys() {
        val provider = provider(key = "provider-secret")
        val model = CatalogModel(customModelId(provider.id, "vendor/model"), "Provider model", contextLength = 8_192,
            parameters = setOf("tools"))
        val router = model.copy(id = "vendor/router-model")
        val openAi = model.copy(id = "openai-direct/gpt-4.1")
        val config = AgentConfig(apiKey = "router-secret", openAiKey = "direct-secret", modelProviders = listOf(provider),
            enableShellSandbox = true, enableWebSearch = true, enableWorkspaceFiles = true, imageGeneration = true,
            decisionsTool = true, deviceTools = true, openAiWebSearch = true,
            extraToolsJson = """[{"type":"openrouter:web_fetch"}]""",
            sdk = SdkSettings(routingVariant = "floor", fallbackModels = router.id, followUpModel = openAi.id))

        val options = runtimeOptions(config.forCustomRun(), Workspace(containerId = "router-container"), "Hi",
            model, listOf(router, model, openAi), appActions = true)
        assertEquals(CUSTOM_PROVIDER_RUNTIME_KEY, options.getString("apiKey"))
        assertFalse(options.toString().contains("-secret"))
        assertFalse(options.getBoolean("shell"))
        assertFalse(options.getBoolean("webSearch"))
        assertFalse(options.getBoolean("workspaceFiles"))
        assertTrue(options.getBoolean("deviceTools"))
        assertFalse(options.has("containerId"))
        assertFalse(options.has("imageGeneration"))
        assertEquals(0, options.getJSONArray("extraTools").length())
        assertEquals(0, options.getJSONArray("customTools").length())
        assertEquals(0, options.getJSONArray("bodyBuilderModels").length())
        assertEquals(setOf(model.id), options.getJSONObject("modelDetails").keys().asSequence().toSet())

        val routerOptions = runtimeOptions(config, Workspace(), "Hi", router, listOf(router, model, openAi), appActions = true)
        assertEquals(1, routerOptions.getJSONArray("bodyBuilderModels").length())
        assertEquals(router.id, routerOptions.getJSONArray("bodyBuilderModels").getString(0))
    }

    @Test
    fun customRequestsUseOnlyUpstreamModelIdsFromTheSelectedProvider() {
        val raw = """{"model":"custom/ou/vendor/model","input":"Hello","provider":{"order":["a"]}}"""
        val request = JSONObject(customProviderRequestBody(raw, "ou"))
        assertEquals("vendor/model", request.getString("model"))
        assertEquals("Hello", request.getJSONArray("messages").getJSONObject(0).getString("content"))
        assertFalse(request.has("provider"))
        assertThrows(IOException::class.java) { customProviderRequestBody(raw, "another") }
        assertThrows(IOException::class.java) { customProviderRequestBody(raw.replace("custom/ou/", ""), "ou") }
    }
}
