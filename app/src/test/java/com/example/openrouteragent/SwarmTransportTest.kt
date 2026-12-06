package com.example.openrouteragent

import com.example.openrouteragent.data.swarm.*
import com.example.openrouteragent.ui.swarm.checkDetailPreview
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class SwarmTransportTest {
    @Test fun keyOnlyOnLaunchAndNoRedirects() {
        val api = SwarmApiClient(SwarmServer("https://example.com/swarm","test-secret"))
        val launch = api.launchRequest(SwarmLaunch("test", agents = emptyList()),"test-router-key")
        assertEquals("test-router-key", launch.header("X-OpenRouter-Key"))
        assertEquals("test-secret", launch.header("X-Swarm-Dev-Secret"))
        assertEquals("/swarm/v1/swarms", launch.url.encodedPath)
        for (request in listOf(api.request("health").build(), api.request("v1","swarms","r","snapshot").build(),
            api.request("v1","swarms","r","stream", after = 42).build(),
            api.request("v1","swarms","r","stop").build(), api.request("v1","swarms","r","interject").build())) {
            assertNull(request.header("X-OpenRouter-Key"))
            assertEquals("test-secret",request.header("X-Swarm-Dev-Secret"))
        }
        assertEquals("42",api.request("v1","swarms","r","stream",after=42).build().url.queryParameter("afterEventId"))
        assertFalse(api.http.followRedirects)
        assertFalse(api.http.retryOnConnectionFailure)
    }
    @Test fun launchRequestCarriesEachAgentsSkills() {
        val api = SwarmApiClient(SwarmServer("https://example.com/swarm","test-secret"))
        val spec = SwarmLaunch("goal", agents = listOf(SwarmAgentSpec("lead", "Lead", "m", entrypoint = true, skills = listOf("python")),
            SwarmAgentSpec("helper", "Helper", "m", skills = emptyList()), SwarmAgentSpec("other", "Other", "m")))
        val body = okio.Buffer().also { requireNotNull(api.launchRequest(spec, "test-router-key").body).writeTo(it) }.readUtf8()
        val agents = kotlinx.serialization.json.Json.parseToJsonElement(body).jsonObject.getValue("agents").jsonArray
        assertEquals("[\"python\"]", agents[0].jsonObject["skills"].toString())
        assertEquals("[]", agents[1].jsonObject["skills"].toString())
        assertFalse("skills" in agents[2].jsonObject)
    }
    @Test fun AndroidIsTheOnlyTargetAtMiniAppPlanningAndLaunch() {
        val api = SwarmApiClient(SwarmServer("https://example.com/swarm", "test-secret"))
        fun payload(request: okhttp3.Request): String =
            okio.Buffer().also { requireNotNull(request.body).writeTo(it) }.readUtf8()
        val request = SwarmProposalRequest("Make a rhythm game")
        val proposal = swarmJson.decodeFromString<SwarmProposalRequest>(payload(api.proposeRequest(request, "key")))
        assertTrue(proposal.prompt.startsWith(request.prompt))
        assertTrue(proposal.prompt.contains("Android System WebView on phones is the only target"))
        assertTrue(proposal.prompt.contains("48px"))

        val launch = SwarmLaunch("Revised plan", agents = emptyList(), originalPrompt = request.prompt,
            deliverable = deliverableFor("miniapp"))
        val sent = swarmJson.decodeFromString<SwarmLaunch>(payload(api.launchRequest(launch, "key")))
        assertTrue(sent.goal.startsWith(launch.goal))
        assertTrue(sent.goal.contains("launch offline"))
        assertEquals(request.prompt, sent.originalPrompt)
        assertEquals(sent, swarmJson.decodeFromString<SwarmLaunch>(payload(api.launchRequest(sent, "key"))))

        val website = request.copy(outputType = "website")
        assertEquals(website, swarmJson.decodeFromString<SwarmProposalRequest>(payload(api.proposeRequest(website, "key"))))
        val document = launch.copy(deliverable = deliverableFor("document"))
        assertEquals(document, swarmJson.decodeFromString<SwarmLaunch>(payload(api.launchRequest(document, "key"))))
    }
    @Test fun resultRequestsCarryTheSecretButNoKey() {
        val api = SwarmApiClient(SwarmServer("https://example.com/swarm","test-secret"))
        assertEquals("/swarm/v1/swarms/r/result", api.resultRequest("r").url.encodedPath)
        assertEquals("/swarm/v1/swarms/r/result/download", api.resultDownloadRequest("r").url.encodedPath)
        val file = api.resultFileRequest("r", "site/index page.html")
        assertEquals("/swarm/v1/swarms/r/result/file", file.url.encodedPath)
        assertEquals("site/index page.html", file.url.queryParameter("path"))
        for (request in listOf(api.resultRequest("r"), api.resultDownloadRequest("r"), file)) {
            assertNull(request.header("X-OpenRouter-Key"))
            assertEquals("test-secret", request.header("X-Swarm-Dev-Secret"))
        }
    }
    @Test fun resultManifestDecodes() {
        val result = swarmJson.decodeFromString<SwarmResult>("""{"runId":"r","goal":"g","status":"COMPLETED","ended":true,"source":"files",
            "primary":"site/index.html","files":[{"path":"site/index.html","size":12,"mime":"text/html","version":2,"ownerNodeId":"lead",
            "ownerName":"Lead","updatedAt":5,"extra":1},{"path":"site/style.css","size":4,"mime":"text/css"}],"totalBytes":16,
            "download":{"filename":"g.zip","mime":"application/zip","kind":"zip"},"summary":"Built it.","future":true}""")
        assertEquals("index.html", result.primaryFile!!.name)
        assertEquals("zip", result.download!!.kind)
        assertEquals(16L, result.totalBytes)
        assertNull(swarmJson.decodeFromString<SwarmResult>("""{"runId":"r"}""").primaryFile)
        // A server from before deliverables sends none of the new fields.
        assertNull(result.deliverable)
        assertNull(result.checks)
        assertFalse(result.miniApp)
    }
    @Test fun resultWithDeliverableChecksAndMiniAppDecodes() {
        val result = swarmJson.decodeFromString<SwarmResult>("""{"runId":"r","ended":true,"source":"files","primary":"index.html",
            "files":[{"path":"index.html","size":10,"mime":"text/html"},{"path":"manifest.json","size":5,"mime":"application/json"}],
            "deliverable":{"type":"miniapp","primary":"index.html","files":["index.html","manifest.json"],"checks":[],"acceptance":null},
            "checks":{"checkedAt":7,"attempt":1,"passed":2,"failed":1,"skipped":1,"ranAtFinish":false,"results":[
              {"kind":"exists","label":"index.html exists","path":"index.html","status":"passed"},
              {"kind":"json","label":"manifest.json is valid JSON","path":"manifest.json","status":"passed"},
              {"kind":"miniapp","label":"index.html follows the mini app rules","path":"index.html","status":"failed","detail":"Add a non-empty <title>."},
              {"kind":"command","label":"`node --check app.js` succeeds","command":"node --check app.js","status":"skipped","detail":"No sandbox."},
              {"kind":"future","label":"something new","status":"passed","extra":true}]},
            "miniApp":true}""")
        assertEquals("miniapp", result.deliverable!!.type)
        val checks = result.checks!!
        assertEquals(4, checks.total)
        assertFalse(checks.ranAtFinish)
        assertEquals(listOf("passed", "passed", "failed", "skipped", "passed"), checks.results.map { it.status })
        assertEquals("node --check app.js", checks.results[3].command)
        assertEquals("Add a non-empty <title>.", checks.results[2].detail)
        assertTrue(result.miniApp)
        assertTrue(swarmJson.decodeFromString<SwarmResult>("""{"runId":"r","checks":{"passed":1}}""").checks!!.ranAtFinish)
    }
    @Test fun checkDetailsAreShortened() {
        assertEquals("Exit code 1\n…\nline 9\nline 10", checkDetailPreview("Exit code 1\n" + (1..10).joinToString("\n") { "line $it" }))
        assertEquals("Timed out", checkDetailPreview("  Timed out \n"))
    }
    @Test fun miniAppRequestCarriesTheSecretButNoKey() {
        val api = SwarmApiClient(SwarmServer("https://example.com/swarm","test-secret"))
        val request = api.resultMiniAppRequest("r")
        assertEquals("/swarm/v1/swarms/r/result/miniapp", request.url.encodedPath)
        assertEquals("GET", request.method)
        assertEquals("test-secret", request.header("X-Swarm-Dev-Secret"))
        assertNull(request.header("X-OpenRouter-Key"))
    }
    @Test(expected = IllegalArgumentException::class) fun rejectsCleartext() {
        SwarmApiClient(SwarmServer("http://example.com","test-secret"))
    }
}
