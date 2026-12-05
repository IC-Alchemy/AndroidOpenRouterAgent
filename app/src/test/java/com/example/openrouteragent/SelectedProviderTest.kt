package com.example.openrouteragent

import com.example.openrouteragent.data.swarm.*
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Plain chat calls and the swarm client follow the selected model's provider, and each key only goes to its own host. */
class SelectedProviderTest {
    private val acme = ModelProvider("acme", "Acme", "https://api.acme.test/v1/", apiKey = "acme-secret")
    private val config = AgentConfig(apiKey = "sk-or-secret", openAiKey = "sk-openai-secret", modelProviders = listOf(acme))
    private val api = SwarmApiClient(SwarmServer("https://example.com/swarm", "test-secret"))

    @Test fun sideConversationUsesTheSavedProvidersUrlKeyAndModel() {
        val target = SideTarget.from(conversationTarget(config, "custom/acme/big-model"))
        assertEquals("https://api.acme.test/v1/chat/completions", target.url)
        assertEquals("acme-secret", target.apiKey)
        assertEquals("big-model", target.model)
        assertEquals("Acme", target.label)
        assertFalse(target.openRouter)
        val body = sideRequestBody(target, listOf(SideTextMessage(true, "hi")), null)
        assertEquals("big-model", body.getString("model"))
        assertFalse(body.has("stream_options"))
        assertFalse("the key is not in the description", target.toString().contains("acme-secret"))
    }

    @Test fun aMissingProviderKeyIsNamed() {
        val noKey = config.copy(modelProviders = listOf(acme.copy(apiKey = "")))
        val e = assertThrows(ConversationSetupException::class.java) { conversationTarget(noKey, "custom/acme/big-model") }
        assertEquals("Add your Acme API key in Settings first.", e.message)
    }

    @Test fun titlesSendOpenRouterFieldsOnlyToOpenRouter() {
        val openRouter = titleRequest("Plan a trip")
        assertTrue(openRouter.has("reasoning"))
        val custom = titleRequest("Plan a trip", "big-model", conversationTarget(config, "custom/acme/big-model"))
        assertEquals("big-model", custom.getString("model"))
        assertFalse(custom.has("reasoning"))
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

    @Test fun swarmOnAnotherProviderSendsItsBaseAndKeyAndNotTheOpenRouterKey() {
        val provider = SwarmProvider.forConfig(config.copy(model = "custom/acme/big-model"))
        assertFalse(provider.isOpenRouter)
        val requests = listOf(
            api.launchRequest(SwarmLaunch("g", agents = emptyList()), provider),
            api.proposeRequest(SwarmProposalRequest("g"), provider),
            api.planRequest(PlanRequest("g", PlannerChoice("chat", "big-model")), provider),
            api.continueRequest("run-1", ContinueRequest(maxBudget = 2.0, maxTurns = 4, backupModel = null, message = null), provider),
            api.summaryRequest("run-1", "big-model", provider),
        )
        for (request in requests) {
            assertEquals(request.url.toString(), "https://api.acme.test/v1", request.header("X-Provider-Base-Url"))
            assertEquals("acme-secret", request.header("X-Provider-Key"))
            assertNull(request.header("X-OpenRouter-Key"))
        }
        assertFalse(provider.toString().contains("acme-secret"))
    }

    @Test fun swarmOnOpenAiDirectSendsOpenAisBase() {
        val provider = SwarmProvider.forConfig(config.copy(model = "openai-direct/gpt-5"))
        val request = api.launchRequest(SwarmLaunch("g", agents = emptyList()), provider)
        assertEquals("https://api.openai.com/v1", request.header("X-Provider-Base-Url"))
        assertEquals("sk-openai-secret", request.header("X-Provider-Key"))
        assertNull(request.header("X-OpenRouter-Key"))
    }

    @Test fun swarmModelsAreTheProvidersOwnIds() {
        val selected = config.copy(model = "custom/acme/big-model")
        val provider = SwarmProvider.forConfig(selected)
        val catalog = listOf(
            CatalogModel("deepseek/deepseek-v4", "DeepSeek", 0, parameters = setOf("tools")),
            CatalogModel("custom/acme/small-model", "Acme: small-model", 0, parameters = setOf("tools")),
            CatalogModel("custom/acme/big-model", "Acme: big-model", 0, parameters = setOf("tools")),
            CatalogModel("custom/other/x", "Other: x", 0, parameters = setOf("tools")),
        )
        val models = provider.models(catalog)
        assertEquals(listOf("small-model", "big-model"), models.map { it.id })
        assertEquals("big-model", provider.defaultModel(selected, models))
        assertEquals(PlannerChoice("chat", "big-model"), plannerFor(selected.copy(decisionsTool = true), "big-model"))
    }

    @Test fun swarmMissingKeyNamesTheSelectedProvider() {
        val provider = SwarmProvider.forConfig(config.copy(model = "custom/acme/big-model",
            modelProviders = listOf(acme.copy(apiKey = ""))))
        assertEquals("Add your Acme API key in Settings first.", provider.problem)
        val e = assertThrows(IllegalArgumentException::class.java) { api.launchRequest(SwarmLaunch("g", agents = emptyList()), provider) }
        assertEquals("Add your Acme API key in Settings first.", e.message)
        assertEquals("an Acme key", swarmKeyPhrase(provider.name))
    }

    @Test fun swarmSummaryBodyCarriesTheModel() {
        val request = api.summaryRequest("run-1", "big-model", SwarmProvider.forConfig(config.copy(model = "custom/acme/big-model")))
        val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
        assertEquals("big-model", JSONObject(body).getString("model"))
    }
}
