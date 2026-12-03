package com.example.openrouteragent

import com.example.openrouteragent.data.swarm.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class SwarmContractTest {
    @Test fun launchJsonCarriesLibraryFields() {
        val launch = SwarmLaunch("g", agents = listOf(SwarmAgentSpec("producer", "Producer", "m", entrypoint = true, catalogId = "producer")),
            hiring = Hiring.CATALOG)
        val json = swarmJson.encodeToString(launch)
        assertTrue(json, json.contains("\"hiring\":\"CATALOG\""))
        assertTrue(json, json.contains("\"questionWaitMinutes\":10"))
        assertTrue(json, json.contains("\"catalogId\":\"producer\""))
    }
    @Test fun planRequestHasKeyHeaderAndPath() {
        val api = SwarmApiClient(SwarmServer("https://example.com/swarm", "test-secret"))
        val request = api.planRequest(PlanRequest("goal", PlannerChoice("decision", "typesafe/jev-1.13")), "test-router-key")
        assertTrue(request.url.encodedPath.endsWith("/v1/swarms/plan"))
        assertEquals("test-router-key", request.header("X-OpenRouter-Key"))
        assertEquals("test-secret", request.header("X-Swarm-Dev-Secret"))
        assertEquals("POST", request.method)
        val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
        assertEquals("decision", Json.parseToJsonElement(body).jsonObject["planner"]!!.jsonObject["kind"]!!.jsonPrimitive.content)
        // A reasoning planner can take longer than the default 30 s read timeout; planning must not fall back for that.
        assertTrue(api.planningHttp.readTimeoutMillis >= 90_000)
        val library = api.libraryRequest()
        assertTrue(library.url.encodedPath.endsWith("/v1/catalog"))
        assertNull(library.header("X-OpenRouter-Key"))
    }
    @Test fun decodesPlanAndNewEvents() {
        val plan = swarmJson.decodeFromString<TeamPlan>("""{"lead":{"id":"producer","why":"starter lead"},
            "members":[{"id":"coder","why":"70% match"}],"workers":[{"id":"web_researcher","attachTo":"coder","why":"x"}],"costUsd":0.003}""")
        assertEquals("producer", plan.lead.id)
        assertEquals("coder", plan.workers.single().attachTo)
        val library = swarmJson.decodeFromString<SwarmLibrary>("""{"version":"abc","agents":[{"id":"coder","name":"Coder","group":"General",
            "kind":"local","summary":"s","suggestedRole":"member"}]}""")
        assertEquals("Coder", library.agents.single().name)
        val expired = swarmJson.decodeFromString<SwarmEvent>("""{"eventId":7,"eventType":"HUMAN_INPUT_EXPIRED","nodeId":"n",
            "payload":{"requestId":"5","nodeId":"n","assumption":"a"}}""")
        assertEquals(EventType.HUMAN_INPUT_EXPIRED, expired.eventType)
        val answered = swarmJson.decodeFromString<SwarmEvent>("""{"eventId":8,"eventType":"HUMAN_INPUT_ANSWERED","nodeId":"n",
            "payload":{"requestId":"5","nodeId":"n","late":true}}""")
        assertEquals(EventType.HUMAN_INPUT_ANSWERED, answered.eventType)
        val pending = swarmJson.decodeFromString<HumanInput>("""{"nodeId":"n","question":"q","requestId":"5","urgency":"critical",
            "assumption":null,"expiresAt":null,"expired":false}""")
        assertEquals("critical", pending.urgency)
        assertEquals("important", swarmJson.decodeFromString<HumanInput>("""{"nodeId":"n","question":"q"}""").urgency)
    }

    @Test fun backupModelAndContinueRequest() {
        val json = swarmJson.encodeToString(SwarmLaunch("g", agents = emptyList(), backupModel = "deepseek/v4"))
        assertTrue(json, json.contains("\"backupModel\":\"deepseek/v4\""))
        val api = SwarmApiClient(SwarmServer("https://example.com/swarm", "test-secret"))
        val request = api.continueRequest("run-1", ContinueRequest(maxBudget = 8.0, maxTurns = 40, backupModel = null, message = "go on"), "test-router-key")
        assertTrue(request.url.encodedPath.endsWith("/v1/swarms/run-1/continue"))
        assertEquals("test-router-key", request.header("X-OpenRouter-Key"))
        val body = Json.parseToJsonElement(Buffer().also { request.body!!.writeTo(it) }.readUtf8()).jsonObject
        assertEquals(8.0, body["maxBudget"]!!.jsonPrimitive.double, 0.0)
        assertEquals("go on", body["message"]!!.jsonPrimitive.content)
        val run = swarmJson.decodeFromString<SwarmRun>("""{"id":"r","status":"ERROR","reason":"upstream_http_429","maxTurns":12,"resumable":true}""")
        assertTrue(run.resumable)
    }
}
