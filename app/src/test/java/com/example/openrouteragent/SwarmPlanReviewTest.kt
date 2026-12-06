package com.example.openrouteragent

import com.example.openrouteragent.data.swarm.*
import com.example.openrouteragent.ui.swarm.startOverForm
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
        val request = api.proposeRequest(SwarmProposalRequest("make me a website", .5, 12, "a/model", outputType = "website"), "test-router-key")
        assertEquals("/swarm/v1/swarms/proposals", request.url.encodedPath)
        assertEquals("POST", request.method)
        assertEquals("test-router-key", request.header("X-OpenRouter-Key"))
        assertEquals("test-secret", request.header("X-Swarm-Dev-Secret"))
        val body = Buffer().also { requireNotNull(request.body).writeTo(it) }.readUtf8()
        val json = Json.parseToJsonElement(body).jsonObject
        assertEquals("make me a website", json["prompt"]?.jsonPrimitive?.content)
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

    @Test fun startingOverKeepsTheOutputChosenInReview() {
        val draft = SwarmDraft(SwarmProposalRequest("Make a thing"), SwarmProposal(deliverable = Deliverable("website")))
        val next = startOverForm(LauncherForm(goal = "typed"), draft)
        assertEquals("website", next.output)
        assertEquals("Make a thing", next.goal)
    }

    @Test fun miniAppReplacesWhateverWasProposed() {
        val site = Deliverable("website", "index.html", listOf("index.html", "a.css"), listOf(DeliverableCheck(command = "serve")), "on 8080")
        assertEquals(Deliverable("miniapp", "index.html", listOf("index.html", "manifest.json")), deliverableFor("miniapp", site))
        assertEquals(site, deliverableFor("website", site))
        assertEquals(Deliverable("document"), deliverableFor("document", site))
        assertEquals(Deliverable("website", "index.html", listOf("index.html")), deliverableFor("website"))
        assertEquals("Splits a bill.", deliverableFor("miniapp", Deliverable("miniapp", acceptance = "Splits a bill.")).acceptance)
    }

    @Test fun theChosenOutputWinsOverWhateverTheServerProposed() {
        val site = proposal.copy(deliverable = Deliverable("website", "index.html", listOf("index.html")))
        assertEquals(deliverableFor("miniapp"), site.withOutput("miniapp").deliverable)
        assertEquals(deliverableFor("miniapp"), proposal.withOutput("miniapp").deliverable)
    }

    @Test fun theProposalRequestSaysWhichOutputWasChosen() {
        val api = SwarmApiClient(SwarmServer("https://example.com/swarm", "test-secret"))
        val request = api.proposeRequest(SwarmProposalRequest("x", .5, 12, "a/model"), "k")
        val body = Buffer().also { requireNotNull(request.body).writeTo(it) }.readUtf8()
        assertEquals("miniapp", Json.parseToJsonElement(body).jsonObject["outputType"]?.jsonPrimitive?.content)
    }

    @Test fun theResultCarriesTheOwnerReportWhenThereIsOne() {
        assertEquals("What you got", swarmJson.decodeFromString<SwarmResult>("""{"runId":"r","report":"What you got"}""").report)
        assertNull(swarmJson.decodeFromString<SwarmResult>("""{"runId":"r"}""").report)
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

    // --- skills and the single shell agent ---

    private val skillList = listOf(SwarmSkill("python", "Python", "Writes and runs Python"), SwarmSkill("code_review", "Code review", "Reviews diffs"),
        SwarmSkill("shell", "Sandbox shell", "Given automatically", auto = true))

    @Test fun decodesSkillsOnTheProposalAndItsAgentsAndToleratesTheirAbsence() {
        val decoded = swarmJson.decodeFromString<SwarmProposal>("""
            {"improvedPlan":"y","agents":[{"id":"a","name":"A","skills":["python","code_review"]},{"id":"b","name":"B","skills":[]},{"id":"c"}],
             "skills":[{"id":"python","name":"Python","summary":"Writes and runs Python"},
                       {"id":"shell","name":"Sandbox shell","summary":"Given automatically","auto":true,"extra":1}]}
        """.trimIndent())
        assertEquals(listOf("python", "code_review"), decoded.agents[0].skills)
        assertEquals(emptyList<String>(), decoded.agents[1].skills)
        assertNull(decoded.agents[2].skills)
        assertEquals(listOf(false, true), decoded.skills.map { it.auto })
        assertEquals(listOf("python"), decoded.skills.assignable().map { it.id })
        // A server from before skills sends neither.
        val old = swarmJson.decodeFromString<SwarmProposal>("""{"improvedPlan":"y","agents":[{"id":"a"}]}""")
        assertTrue(old.skills.isEmpty())
        assertNull(old.agents.single().skills)
    }

    @Test fun decodesSkillsInTheCatalog() {
        val catalog = swarmJson.decodeFromString<SwarmLibrary>("""
            {"version":"v2","shellAvailable":true,
             "agents":[{"id":"coder","name":"Coder","group":"General","kind":"local","summary":"Code","suggestedRole":"member","skills":["python"]}],
             "skills":[{"id":"python","name":"Python","summary":"s"},{"id":"shell","name":"Sandbox shell","summary":"s","auto":true}]}
        """.trimIndent())
        assertEquals(listOf("python"), catalog.agents.single().skills)
        assertEquals(listOf("python", "shell"), catalog.skills.map { it.id })
        val old = swarmJson.decodeFromString<SwarmLibrary>("""
            {"version":"v1","agents":[{"id":"coder","name":"Coder","group":"General","kind":"local","summary":"Code","suggestedRole":"member"}]}
        """.trimIndent())
        assertTrue(old.skills.isEmpty())
        assertTrue(old.agents.single().skills.isEmpty())
    }

    @Test fun launchSendsEachAgentsSkillsWhenTheServerHasThem() {
        val team = listOf(proposal.agents[0].copy(skills = listOf(" python ", "shell", "python", "")),
            proposal.agents[1].copy(skills = emptyList()), ProposedAgent("added", "Added", isNew = true))
        val launch = proposal.copy(skills = skillList).toLaunch("plan", team, .5, 12, "m")
        assertEquals(listOf(listOf("python"), emptyList(), null), launch.agents.map { it.skills })
        val agents = Json.parseToJsonElement(swarmJson.encodeToString(launch)).jsonObject.getValue("agents").jsonArray
        assertEquals(listOf("python"), agents[0].jsonObject.getValue("skills").jsonArray.map { it.jsonPrimitive.content })
        assertTrue(agents[1].jsonObject.getValue("skills").jsonArray.isEmpty())
        // No list: the agent keeps its library defaults (or none, if new), so nothing is sent.
        assertFalse("skills" in agents[2].jsonObject)
    }

    @Test fun aServerWithoutSkillsGetsNone() {
        val team = listOf(proposal.agents[0].copy(skills = listOf("python")), proposal.agents[1])
        val agents = Json.parseToJsonElement(swarmJson.encodeToString(proposal.toLaunch("plan", team, .5, 12, "m")))
            .jsonObject.getValue("agents").jsonArray
        assertTrue(agents.none { "skills" in it.jsonObject })
    }

    @Test fun atMostSixSkillsPerAgent() {
        val supported = proposal.copy(skills = (1..8).map { SwarmSkill("s$it", "Skill $it") })
        val seven = proposal.agents[1].copy(skills = (1..7).map { "s$it" })
        val refused = runCatching { supported.toLaunch("plan", listOf(proposal.agents[0], seven), .5, 12, "m") }.exceptionOrNull()
        assertEquals("UX Writer can have at most 6 skills. Remove one.", refused?.message)
        var agent = ProposedAgent("a", "A")
        for (skill in supported.skills) agent = agent.withSkill(skill.id)
        assertEquals((1..6).map { "s$it" }, agent.skills)
        assertTrue(agent.skillsToAdd(supported.skills).isEmpty())
        assertEquals(listOf("s2", "s3", "s4", "s5", "s6"), agent.withoutSkill("s1").skills)
        assertEquals(agent, agent.withSkill("s1"))
    }

    @Test fun theSkillsToAddLeaveOutTheShellAndTheOnesTheAgentHas() {
        val agent = ProposedAgent("a", "A", skills = listOf("python"))
        assertEquals(listOf("code_review"), agent.skillsToAdd(skillList).map { it.id })
        assertEquals(listOf("python", "code_review"), ProposedAgent("b", "B").skillsToAdd(skillList).map { it.id })
        // A server that leaves out auto still never offers its shell skill.
        assertTrue(ProposedAgent("c", "C").skillsToAdd(listOf(SwarmSkill("shell", "Sandbox shell"))).isEmpty())
    }

    @Test fun turningTheShellOnForOneAgentTurnsItOffForTheOthers() {
        val team = listOf(ProposedAgent("a", "A", enableShell = true), ProposedAgent("b", "B"), ProposedAgent("c", "C"))
        assertEquals(listOf(false, true, false), team.withShell(1, true).map { it.enableShell })
        assertEquals(listOf(false, false, false), team.withShell(0, false).map { it.enableShell })
        // Turning one off leaves the others as they were.
        assertEquals(listOf(true, false, false), team.withShell(2, false).map { it.enableShell })
    }

    @Test fun aProposalWithSeveralShellAgentsKeepsOnlyTheFirst() {
        val team = listOf(ProposedAgent("a", "A"), ProposedAgent("b", "B", enableShell = true), ProposedAgent("c", "C", enableShell = true))
        assertEquals(listOf(false, true, false), team.withOneShell().map { it.enableShell })
        assertEquals(team.take(1), team.take(1).withOneShell())
        val launch = proposal.copy(shellAvailable = true).toLaunch("plan", team, .5, 12, "m")
        assertEquals(listOf(false, true, false), launch.agents.map { it.enableShell })
        assertFalse(proposal.toLaunch("plan", team, .5, 12, "m").agents.any { it.enableShell })
    }

    @Test fun launchRefusalsAboutAnAgentNameIt() {
        val spec = proposal.copy(skills = skillList).toLaunch("plan",
            listOf(proposal.agents[0], proposal.agents[1].copy(skills = listOf("python", "rust"))), .5, 12, "m")
        assertEquals("this server has no skill \"rust\" for UX Writer; remove it", launchRefusal("agents.1.skills.1: unknown skill", spec))
        assertEquals("this server has no skill number 4 for Lead; remove it", launchRefusal("agents.0.skills.3: unknown skill", spec))
        assertEquals("only one agent can be the VPS Build Verifier. Remove access for UX Writer",
            launchRefusal("agents.1.enableShell: only one agent can use the shell", spec))
        assertEquals("Lead, catalogId: unknown library agent", launchRefusal("agents.0.catalogId: unknown library agent", spec))
        // Anything not about one of these agents comes back as it was.
        assertEquals("agents.9.enableShell: only one agent can use the shell", launchRefusal("agents.9.enableShell: only one agent can use the shell", spec))
        assertEquals("deliverable.files.0: use a relative path", launchRefusal("deliverable.files.0: use a relative path", spec))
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
