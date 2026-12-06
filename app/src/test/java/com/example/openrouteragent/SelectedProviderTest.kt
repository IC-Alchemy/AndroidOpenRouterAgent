package com.example.openrouteragent

import com.example.openrouteragent.data.swarm.*
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Plain chat calls and the swarm client follow the selected model's provider, and each key only goes to its own host. */
class SelectedProviderTest {
    private val config = AgentConfig(apiKey = "sk-or-secret", openAiKey = "sk-openai-secret")
    private val api = SwarmApiClient(SwarmServer("https://example.com/swarm", "test-secret"))

    @Test fun titlesSendOpenRouterFieldsOnlyToOpenRouter() {
        val openRouter = titleRequest("Plan a trip")
        assertTrue(openRouter.has("reasoning"))
        val openAi = titleRequest("Plan a trip", "gpt-5", conversationTarget(config, "openai-direct/gpt-5"))
        assertFalse(openAi.has("reasoning"))
        assertFalse(openAi.has("max_tokens"))
        assertFalse(openAi.has("temperature"))
        assertEquals("low", openAi.getString("reasoning_effort"))
    }

    @Test fun swarmOnOpenRouterSendsOnlyTheOpenRouterKey() {
        val provider = SwarmProvider.forConfig(config)
        assertTrue(provider.isOpenRouter)
        val request = api.launchRequest(SwarmLaunch("g", agents = emptyList()), provider)
        assertEquals("sk-or-secret", request.header("X-OpenRouter-Key"))
        assertNull(request.header("X-Provider-Base-Url"))
        assertNull(request.header("X-Provider-Key"))
    }

    @Test fun swarmOnOpenAiDirectSendsOpenAisBase() {
        val provider = SwarmProvider.forConfig(config.copy(model = "openai-direct/gpt-5"))
        val request = api.launchRequest(SwarmLaunch("g", agents = emptyList()), provider)
        assertEquals("https://api.openai.com/v1", request.header("X-Provider-Base-Url"))
        assertEquals("sk-openai-secret", request.header("X-Provider-Key"))
        assertNull(request.header("X-OpenRouter-Key"))
    }

    @Test fun swarmModelsAreTheProvidersOwnIds() {
        val selected = config.copy(model = "openai-direct/gpt-5")
        val provider = SwarmProvider.forConfig(selected)
        val catalog = listOf(
            CatalogModel("deepseek/deepseek-v4", "DeepSeek", 0, parameters = setOf("tools")),
            CatalogModel("openai-direct/gpt-5-mini", "OpenAI: gpt-5-mini", 0, parameters = setOf("tools")),
            CatalogModel("openai-direct/gpt-5", "OpenAI: gpt-5", 0, parameters = setOf("tools")),
        )
        val models = provider.models(catalog)
        assertEquals(listOf("gpt-5-mini", "gpt-5"), models.map { it.id })
        assertEquals("gpt-5", provider.defaultModel(selected, models))
        // OpenRouter is the only provider the decision planner can run on.
        assertEquals(PlannerChoice("chat", "gpt-5"), plannerFor(selected.copy(decisionsTool = true), "gpt-5"))
    }

    @Test fun openRouterSwarmLeavesOutOpenAiModels() {
        val provider = SwarmProvider.forConfig(config)
        val catalog = listOf(
            CatalogModel("deepseek/deepseek-v4", "DeepSeek", 0, parameters = setOf("tools")),
            CatalogModel("openai-direct/gpt-5", "OpenAI: gpt-5", 0, parameters = setOf("tools")),
        )
        assertEquals(listOf("deepseek/deepseek-v4"), provider.models(catalog).map { it.id })
        assertNull(provider.wireModel("openai-direct/gpt-5"))
    }

    @Test fun swarmMissingKeyNamesTheSelectedProvider() {
        val provider = SwarmProvider.forConfig(config.copy(model = "openai-direct/gpt-5", openAiKey = ""))
        assertEquals("Add your OpenAI API key in Settings first.", provider.problem)
        val e = assertThrows(IllegalArgumentException::class.java) { api.launchRequest(SwarmLaunch("g", agents = emptyList()), provider) }
        assertEquals("Add your OpenAI API key in Settings first.", e.message)
        assertEquals("an OpenAI key", swarmKeyPhrase(provider.name))
    }

    @Test fun swarmSummaryBodyCarriesTheModel() {
        val request = api.summaryRequest("run-1", "gpt-5", SwarmProvider.forConfig(config.copy(model = "openai-direct/gpt-5")))
        val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
        assertEquals("gpt-5", JSONObject(body).getString("model"))
    }
}
