package com.example.openrouteragent

import com.example.openrouteragent.data.swarm.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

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

    // --- run replays: the list, the bundle and the AI summary ---

    @Test fun apiPaths() {
        val api = SwarmApiClient(SwarmServer("https://example.com/swarm", "test-secret"))
        val runs = api.runsRequest()
        assertEquals("GET", runs.method)
        assertEquals("/swarm/v1/swarms", runs.url.encodedPath)
        assertEquals("test-secret", runs.header("X-Swarm-Dev-Secret"))
        assertNull(runs.header("X-OpenRouter-Key"))
        val bundle = api.bundleRequest("run-1")
        assertEquals("GET", bundle.method)
        assertEquals("/swarm/v1/swarms/run-1/bundle", bundle.url.encodedPath)
        assertEquals("test-secret", bundle.header("X-Swarm-Dev-Secret"))
        // Reading a bundle needs no OpenRouter key, so none is sent.
        assertNull(bundle.header("X-OpenRouter-Key"))
        val summary = api.summaryRequest("run-1", "vendor/model-x", "test-router-key")
        assertEquals("POST", summary.method)
        assertEquals("/swarm/v1/swarms/run-1/summary", summary.url.encodedPath)
        assertEquals("test-router-key", summary.header("X-OpenRouter-Key"))
        assertEquals("test-secret", summary.header("X-Swarm-Dev-Secret"))
        assertEquals("application/json", summary.body!!.contentType()!!.toString().substringBefore(";"))
        val body = Json.parseToJsonElement(Buffer().also { summary.body!!.writeTo(it) }.readUtf8()).jsonObject
        assertEquals(setOf("model"), body.keys)
        assertEquals("vendor/model-x", body["model"]!!.jsonPrimitive.content)
        // The key rides in a header only: never in the URL or the body.
        assertFalse(summary.url.toString().contains("test-router-key"))
        assertFalse(Buffer().also { summary.body!!.writeTo(it) }.readUtf8().contains("test-router-key"))
        // A run id is one path segment, whatever it holds.
        assertEquals("/swarm/v1/swarms/a%2Fb/bundle", api.bundleRequest("a/b").url.encodedPath)
        assertEquals("/swarm/v1/swarms/..%2F..%2Fx/summary", api.summaryRequest("../../x", "m", "k").url.encodedPath)
    }

    @Test fun summaryNeedsAKeyAndAModel() {
        val api = SwarmApiClient(SwarmServer("https://example.com/swarm", "test-secret"))
        assertThrows(IllegalArgumentException::class.java) { runBlocking { api.summarize("r", "m", "  ") } }
        assertThrows(IllegalArgumentException::class.java) { runBlocking { api.summarize("r", " ", "k") } }
        // A key OkHttp would refuse as a header is refused first, so its text can't turn up in OkHttp's error message.
        val e = assertThrows(IllegalArgumentException::class.java) { runBlocking { api.summarize("r", "m", "secret-key" + 10.toChar() + "X-Evil: 1") } }
        assertFalse(e.message!!, e.message!!.contains("secret-key"))
    }

    @Test fun decodesTheRunList() {
        val list = swarmJson.decodeFromString<List<RunListItem>>("""[
            {"id":"r2","goal":"newer","status":"ERROR","reason":"upstream_http_429","spent":0.0123,"createdAt":2000,"updatedAt":2500,"agents":4,"future":"ignored"},
            {"id":"r1","goal":"older","status":"COMPLETED","reason":null,"spent":1.5,"createdAt":1000,"updatedAt":1100,"agents":2}]""")
        assertEquals(listOf("r2", "r1"), list.map { it.id })
        assertEquals("upstream_http_429", list[0].reason)
        assertNull(list[1].reason)
        assertEquals(0.0123, list[0].spent, 0.0)
        assertEquals(4, list[0].agents)
        val bare = swarmJson.decodeFromString<RunListItem>("""{"id":"r","goal":"g","status":"RUNNING"}""")
        assertEquals(RunListItem("r", "g", "RUNNING"), bare)
    }

    private fun withServer(vararg responses: MockResponse, block: (SwarmApiClient, MockWebServer) -> Unit) = MockWebServer().use { server ->
        responses.forEach { server.enqueue(it) }
        block(SwarmApiClient(SwarmServer(server.url("/").toString().trimEnd('/'), "test-secret"), allowHttpForTests = true), server)
    }

    @Test fun runsAndBundleOverTheWire() = withServer(
        MockResponse().setBody("""[{"id":"r1","goal":"g","status":"COMPLETED","spent":0.5,"createdAt":1,"updatedAt":2,"agents":3}]"""),
        MockResponse().setBody("""{"format":"swarm-run-bundle","version":1, "spacing":  "kept as sent","events":[]}""")) { api, server ->
        assertEquals(listOf(RunListItem("r1", "g", "COMPLETED", null, 0.5, 1, 2, 3)), runBlocking { api.runs() })
        // The bundle is handed back as the server's own text, not re-encoded.
        assertEquals("""{"format":"swarm-run-bundle","version":1, "spacing":  "kept as sent","events":[]}""", runBlocking { api.bundleJson("r1") })
        val first = checkNotNull(server.takeRequest(3, TimeUnit.SECONDS))
        assertEquals("/v1/swarms", first.path)
        assertEquals("test-secret", first.getHeader("X-Swarm-Dev-Secret"))
        val second = checkNotNull(server.takeRequest(3, TimeUnit.SECONDS))
        assertEquals("/v1/swarms/r1/bundle", second.path)
    }

    @Test fun aMissingRunIsA404() = withServer(MockResponse().setResponseCode(404).setBody("""{"error":"run_not_found"}""")) { api, _ ->
        val e = runCatching { runBlocking { api.bundleJson("gone") } }.exceptionOrNull() as SwarmHttpException
        assertEquals(404, e.code)
        assertEquals("run_not_found", e.error)
    }

    @Test fun summarizeReturnsTheRawSummaryAndSendsTheKeyOnlyAsAHeader() {
        val summary = """{"model":"vendor/model-x","generatedAt":5,"uptoEventId":42,"title":"T","overview":"O","chapters":[],"agents":[],"costUsd":0.0071}"""
        withServer(MockResponse().setBody(summary)) { api, server ->
            assertEquals(summary, runBlocking { api.summarize("r1", "vendor/model-x", "test-router-key") })
            val request = checkNotNull(server.takeRequest(3, TimeUnit.SECONDS))
            assertEquals("POST", request.method)
            assertEquals("/v1/swarms/r1/summary", request.path)
            assertEquals("test-router-key", request.getHeader("X-OpenRouter-Key"))
            assertEquals("""{"model":"vendor/model-x"}""", request.body.readUtf8())
        }
    }

    @Test fun aFailedSummaryCarriesItsReasonAndWhatItCost() {
        withServer(MockResponse().setResponseCode(502).setBody("""{"error":"summary_failed","reason":"summary_invalid_json","costUsd":0.0123}""")) { api, _ ->
            val e = runCatching { runBlocking { api.summarize("r1", "m", "test-router-key") } }.exceptionOrNull() as SwarmHttpException
            assertEquals(502, e.code)
            assertEquals("summary_failed", e.error)
            assertEquals("summary_invalid_json", e.reason)
            assertEquals(0.0123, e.costUsd!!, 0.0)
            // Nothing the user's key could leak through.
            assertFalse(e.toString() + e.message, (e.toString() + e.message).contains("test-router-key"))
        }
        // Absent means nothing was billed; it is not reported as zero.
        withServer(MockResponse().setResponseCode(502).setBody("""{"error":"summary_failed","reason":"upstream_http_429"}""")) { api, _ ->
            val e = runCatching { runBlocking { api.summarize("r1", "m", "k") } }.exceptionOrNull() as SwarmHttpException
            assertEquals("upstream_http_429", e.reason)
            assertNull(e.costUsd)
        }
        withServer(MockResponse().setResponseCode(404).setBody("""{"error":"run_not_found"}""")) { api, _ ->
            val e = runCatching { runBlocking { api.summarize("r1", "m", "k") } }.exceptionOrNull() as SwarmHttpException
            assertEquals(404, e.code)
            assertNull(e.costUsd)
        }
        withServer(MockResponse().setResponseCode(502).setBody("<html>bad gateway</html>")) { api, _ ->
            val e = runCatching { runBlocking { api.summarize("r1", "m", "k") } }.exceptionOrNull() as SwarmHttpException
            assertEquals(502, e.code)
            assertNull(e.reason)
            assertNull(e.costUsd)
        }
    }

    @Test fun aRedirectIsNeverFollowedWithTheOwnersCredentials() = withServer(
        MockResponse().setResponseCode(302).setHeader("Location", "http://127.0.0.1:1/steal")) { api, server ->
        val e = runCatching { runBlocking { api.summarize("r1", "m", "test-router-key") } }.exceptionOrNull() as SwarmHttpException
        assertEquals(302, e.code)
        assertEquals(1, server.requestCount)
    }
}
