package com.example.openrouteragent

import com.example.openrouteragent.data.swarm.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class SwarmPlanReviewTest {
    private val proposal = SwarmProposal("p-1", "make me an app", "1. Research. 2. Build. 3. Review.", listOf(
        ProposedAgent("lead", "Lead", "Coordinator", "Splits the work", isNew = false, model = "a/model", entrypoint = true),
        ProposedAgent("ux_writer", "UX Writer", "Copy", "Writes the screen text", isNew = true)))

    @Test fun proposeSendsKeyAndSecretToProposalsPath() {
        val api = SwarmApiClient(SwarmServer("https://example.com/swarm", "test-secret"))
        val request = api.proposeRequest(SwarmProposalRequest("make me an app", .5, 12, "a/model"), "test-router-key")
        assertEquals("/swarm/v1/swarms/proposals", request.url.encodedPath)
        assertEquals("POST", request.method)
        assertEquals("test-router-key", request.header("X-OpenRouter-Key"))
        assertEquals("test-secret", request.header("X-Swarm-Dev-Secret"))
        val body = Buffer().also { requireNotNull(request.body).writeTo(it) }.readUtf8()
        val json = Json.parseToJsonElement(body).jsonObject
        assertEquals("make me an app", json["prompt"]?.jsonPrimitive?.content)
        assertEquals("a/model", json["defaultModel"]?.jsonPrimitive?.content)
        assertFalse(api.planningHttp.followRedirects)
    }

    @Test fun decodesProposalWithUnknownAndMissingFields() {
        val decoded = swarmJson.decodeFromString<SwarmProposal>("""
            {"proposalId":"p-9","originalPrompt":"x","improvedPlan":"y","extra":1,
             "agents":[{"id":"a","name":"A","role":"r","description":"d","isNew":true,"score":0.9},{"id":"b"}]}
        """.trimIndent())
        assertEquals("p-9", decoded.proposalId)
        assertTrue(decoded.agents[0].isNew)
        assertEquals("b", decoded.agents[1].name)
        assertFalse(decoded.agents[1].isNew)
    }

    @Test fun decodesProposalWithAndWithoutDeliverable() {
        val none = swarmJson.decodeFromString<SwarmProposal>("""{"improvedPlan":"y","agents":[]}""")
        assertNull(none.deliverable)
        assertNull(swarmJson.decodeFromString<SwarmProposal>("""{"improvedPlan":"y","deliverable":null}""").deliverable)
        val decoded = swarmJson.decodeFromString<SwarmProposal>("""
            {"improvedPlan":"y","shellAvailable":true,"deliverable":{"type":"miniapp","primary":null,"files":["index.html","manifest.json"],
             "checks":[{"kind":"command","command":"node --check app.js","timeoutSeconds":120,"label":null},
                       {"kind":"json","path":"manifest.json"},{"kind":"lint","path":"x","rules":["a"]}],
             "acceptance":"Splits a bill.","extra":1}}
        """.trimIndent())
        val d = requireNotNull(decoded.deliverable)
        assertEquals("miniapp", d.type)
        assertNull(d.primary)
        assertEquals(listOf("index.html", "manifest.json"), d.files)
        assertEquals(listOf("command", "json", "lint"), d.checks.map { it.kind })
        assertEquals(120, d.checks[0].timeoutSeconds)
        assertEquals(listOf("node --check app.js"), d.commands.map { it.command })
        assertEquals("Splits a bill.", d.acceptance)
        // Missing fields fall back to their defaults.
        val bare = requireNotNull(swarmJson.decodeFromString<SwarmProposal>("""{"deliverable":{"type":"code"}}""").deliverable)
        assertEquals(listOf<String>(), bare.files)
        assertTrue(bare.checks.isEmpty())
    }

    @Test fun approvedDeliverableGoesInTheLaunchCleaned() {
        val deliverable = Deliverable("website", primary = " ", files = listOf(" index.html ", "", "INDEX.html", "css/site.css"),
            checks = listOf(DeliverableCheck("command", command = "  npx html-validate index.html ", timeoutSeconds = 60),
                DeliverableCheck("command", command = "   "), DeliverableCheck("exists", path = "css/site.css")),
            acceptance = "  A one-page site.  ")
        val launch = proposal.copy(deliverable = deliverable).toLaunch("plan", proposal.agents, .5, 12, "m")
        val sent = requireNotNull(launch.deliverable)
        assertNull(sent.primary)
        assertEquals(listOf("index.html", "css/site.css"), sent.files)
        assertEquals(listOf("npx html-validate index.html", null), sent.checks.map { it.command })
        assertEquals(60, sent.checks[0].timeoutSeconds)
        assertEquals("A one-page site.", sent.acceptance)
        val json = Json.parseToJsonElement(swarmJson.encodeToString(launch)).jsonObject.getValue("deliverable").jsonObject
        assertEquals("website", json["type"]?.jsonPrimitive?.content)
        assertFalse("primary" in json)
        val checks = json.getValue("checks").jsonArray
        assertEquals(setOf("kind", "command", "timeoutSeconds"), checks[0].jsonObject.keys)
        assertEquals(setOf("kind", "path"), checks[1].jsonObject.keys)
    }

    @Test fun noDeliverableMeansNoneIsSent() {
        val launch = proposal.toLaunch("plan", proposal.agents, .5, 12, "m")
        assertNull(launch.deliverable)
        assertFalse("deliverable" in Json.parseToJsonElement(swarmJson.encodeToString(launch)).jsonObject)
    }

    @Test fun deliverableRefusesWhatTheServerWould() {
        for (path in listOf("/etc/passwd", "../secret.txt", "site/../../x", "C:\\app\\index.html")) {
            val bad = proposal.copy(deliverable = Deliverable("code", files = listOf(path)))
            assertThrows(path, IllegalArgumentException::class.java) { bad.toLaunch("plan", proposal.agents, .5, 12, "m") }
        }
        assertThrows(IllegalArgumentException::class.java) {
            proposal.copy(deliverable = Deliverable("slides")).toLaunch("plan", proposal.agents, .5, 12, "m")
        }
        assertThrows(IllegalArgumentException::class.java) {
            proposal.copy(deliverable = Deliverable("data", files = (1..41).map { "f$it.csv" })).toLaunch("plan", proposal.agents, .5, 12, "m")
        }
        assertThrows(IllegalArgumentException::class.java) {
            proposal.copy(deliverable = Deliverable("document", acceptance = "x".repeat(1001))).toLaunch("plan", proposal.agents, .5, 12, "m")
        }
    }

    @Test fun editingCommandsKeepsTheOtherChecks() {
        val start = Deliverable("code", checks = listOf(DeliverableCheck("exists", path = "src/app.py"),
            DeliverableCheck("command", command = "pytest -q", timeoutSeconds = 300, label = "tests pass")))
        val edited = start.withCommandLines("pytest -q\n\n  python -m py_compile src/app.py  \n")
        assertEquals(listOf("exists", "command", "command"), edited.checks.map { it.kind })
        assertEquals(DeliverableCheck("command", command = "pytest -q", timeoutSeconds = 300, label = "tests pass"), edited.checks[1])
        assertEquals("python -m py_compile src/app.py", edited.checks[2].command)
        assertNull(edited.checks[2].timeoutSeconds)
        assertEquals(listOf("exists"), start.withCommandLines("").checks.map { it.kind })
        assertEquals(listOf("a.md", "b/c.md"), start.withFileLines(" a.md \n\nb/c.md\n").files)
    }

    @Test fun approvedPlanAndTeamBecomeTheLaunch() {
        val launch = proposal.toLaunch(" Edited plan ", proposal.agents, .75, 8, "default/model")
        assertEquals("Edited plan", launch.goal)
        assertEquals(.75, launch.maxBudget, 0.0)
        assertEquals(8, launch.maxTurns)
        assertEquals("p-1", launch.proposalId)
        assertEquals("make me an app", launch.originalPrompt)
        assertEquals(listOf("lead", "ux_writer"), launch.agents.map { it.id })
        assertEquals(listOf("a/model", "default/model"), launch.agents.map { it.model })
        assertEquals(listOf(true, false), launch.agents.map { it.entrypoint })
        assertEquals(true, launch.agents[1].isNew)
        assertEquals("You are UX Writer, the Copy. Writes the screen text", launch.agents[1].instructions)
    }

    @Test fun sendsSandboxGrantAndInitialTaskOnlyForTheSelectedPeer() {
        val selected = proposal.agents.mapIndexed { index, agent ->
            if (index == 1) agent.copy(enableShell = true, initialTask = "Run the Python check.") else agent
        }
        val supported = proposal.copy(shellAvailable = true)
        val launch = supported.toLaunch("plan", selected, .75, 8, "default/model")
        val agents = Json.parseToJsonElement(swarmJson.encodeToString(launch)).jsonObject["agents"]!!.jsonArray
        assertFalse("enableShell" in agents[0].jsonObject)
        assertFalse("initialTask" in agents[0].jsonObject)
        assertTrue(agents[1].jsonObject.getValue("enableShell").jsonPrimitive.boolean)
        assertEquals("Run the Python check.", agents[1].jsonObject.getValue("initialTask").jsonPrimitive.content)
        assertFalse(proposal.toLaunch("plan", selected, .75, 8, "default/model").agents[1].enableShell)
    }

    @Test fun exactlyOneLeadAndUniqueIds() {
        val team = listOf(ProposedAgent("", "Helper", isNew = true), ProposedAgent("", "Helper_", isNew = true, entrypoint = true),
            ProposedAgent("x", "X", entrypoint = true))
        val launch = proposal.toLaunch("plan", team, .5, 12, "m")
        assertEquals(listOf("helper", "helper-2", "x"), launch.agents.map { it.id })
        assertEquals(listOf(false, true, false), launch.agents.map { it.entrypoint })
        val noLead = proposal.toLaunch("plan", team.map { it.copy(entrypoint = false) }, .5, 12, "m")
        assertEquals(listOf(true, false, false), noLead.agents.map { it.entrypoint })
    }

    @Test fun refusesWhatCannotRun() {
        assertThrows(IllegalArgumentException::class.java) { proposal.toLaunch(" ", proposal.agents, .5, 12, "m") }
        assertThrows(IllegalArgumentException::class.java) { proposal.toLaunch("plan", emptyList(), .5, 12, "m") }
        assertThrows(IllegalArgumentException::class.java) { proposal.toLaunch("plan", listOf(ProposedAgent("a", "A")), .5, 12, "") }
        assertThrows(IllegalArgumentException::class.java) { proposal.toLaunch("plan", proposal.agents, 0.0, 12, "m") }
    }

    @Test fun libraryAgentsKeepTheirServerPrompt() {
        val workers = listOf(buildJsonObject {
            put("type", "openrouter:subagent"); put("catalogId", "datasheet_reader"); put("name", "datasheet_reader"); put("model", "m")
        })
        val team = listOf(ProposedAgent("producer", "Producer", "Lead", "Splits the work", entrypoint = true, catalogId = "producer", tools = workers),
            ProposedAgent("filter_designer", "Filter Designer", catalogId = "filter_designer", instructions = " Keep it under 40 lines. "),
            ProposedAgent("calibrator", "Calibrator", "Tuning", isNew = true))
        val launch = proposal.toLaunch("plan", team, .5, 12, "m")
        assertEquals(listOf("producer", "filter_designer", null), launch.agents.map { it.catalogId })
        assertEquals(listOf("", "Keep it under 40 lines.", "You are Calibrator, the Tuning."), launch.agents.map { it.instructions })
        assertEquals(workers, launch.agents[0].tools)
        val json = Json.parseToJsonElement(swarmJson.encodeToString(launch)).jsonObject["agents"]!!.jsonArray
        assertEquals("producer", json[0].jsonObject["catalogId"]?.jsonPrimitive?.content)
        assertFalse("catalogId" in json[2].jsonObject)
    }

    @Test fun namesFollowTheServerRules() {
        assertThrows(IllegalArgumentException::class.java) {
            proposal.toLaunch("plan", listOf(ProposedAgent("a", "Panel Tester!")), .5, 12, "m")
        }
        val clash = runCatching { proposal.toLaunch("plan", listOf(ProposedAgent("a", "Tester"), ProposedAgent("b", "tester")), .5, 12, "m") }
        assertEquals("Two agents are named tester. Rename one.", clash.exceptionOrNull()?.message)
    }

    @Test fun directLaunchCarriesNoPlanReviewFields() {
        val body = swarmJson.encodeToString(SwarmLaunch("goal", agents = listOf(SwarmAgentSpec("lead", "Lead", "m", entrypoint = true))))
        val json = Json.parseToJsonElement(body).jsonObject
        // Besides the run settings this app always sends (hiring, question wait, backup), a launch that skipped plan review
        // has exactly the fields it had before plan review existed: no proposalId, originalPrompt, role, description, isNew or catalogId.
        assertEquals(setOf("goal", "maxBudget", "maxTurns", "agents", "hiring", "questionWaitMinutes", "backupModel"), json.keys)
        assertEquals(setOf("id", "name", "model", "kind", "entrypoint", "instructions", "tools", "enableAdvisor"),
            json["agents"]!!.jsonArray[0].jsonObject.keys)
    }

    @Test fun approvedLaunchCarriesTheRunSettingsAndTheReviewFields() {
        val launch = proposal.toLaunch("plan", proposal.agents, .75, 8, "default/model", Hiring.INVENT, 20, "b/backup")
        assertEquals(listOf(Hiring.INVENT, 20, "b/backup"), listOf(launch.hiring, launch.questionWaitMinutes, launch.backupModel))
        val json = Json.parseToJsonElement(swarmJson.encodeToString(launch)).jsonObject
        assertEquals("p-1", json["proposalId"]?.jsonPrimitive?.content)
        assertEquals("make me an app", json["originalPrompt"]?.jsonPrimitive?.content)
        assertEquals("INVENT", json["hiring"]?.jsonPrimitive?.content)
        val agent = json["agents"]!!.jsonArray[1].jsonObject
        assertEquals(true, agent["isNew"]?.jsonPrimitive?.boolean)
        assertEquals("Copy", agent["role"]?.jsonPrimitive?.content)
        assertEquals("Writes the screen text", agent["description"]?.jsonPrimitive?.content)
    }
}
