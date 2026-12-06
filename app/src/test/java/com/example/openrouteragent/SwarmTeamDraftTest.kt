package com.example.openrouteragent

import com.example.openrouteragent.data.swarm.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

internal val testLibrary = SwarmLibrary("v1", listOf(
    LibraryAgent("producer", "Producer", "Lead", "local", "Plans", "lead"),
    LibraryAgent("art_director", "Art Director", "Lead", "local", "Concept", "lead"),
    LibraryAgent("filter_designer", "Filter Designer", "DSP and firmware", "local", "Filters", "member"),
    LibraryAgent("coder", "Coder", "General", "local", "Code", "member"),
    LibraryAgent("reviewer", "Reviewer", "General", "local", "Review", "member"),
    LibraryAgent("skeptic", "Skeptic", "General", "local", "Holes", "member"),
    LibraryAgent("web_researcher", "web_researcher", "Workers", "worker", "Web", "worker"),
    LibraryAgent("datasheet_reader", "datasheet_reader", "Workers", "worker", "Datasheets", "worker"),
))

class SwarmTeamDraftTest {
    private fun lib(id: String) = testLibrary.agents.first { it.id == id }
    @Test fun fromPlanBuildsLeadMembersWorkers() {
        val plan = TeamPlan(PlanPick("art_director", "90% match"), listOf(PlanPick("filter_designer", "80% match")),
            listOf(PlanPick("datasheet_reader", "95% match", "filter_designer")))
        val draft = TeamDraft.fromPlan(plan, testLibrary, "m")
        assertNull(draft.note)
        assertEquals(listOf(
            DraftAgent("art_director", "Art Director", "m", "90% match", lead = true),
            DraftAgent("filter_designer", "Filter Designer", "m", "80% match"),
            DraftAgent("datasheet_reader", "datasheet_reader", "m", "95% match", attachTo = "filter_designer"),
        ), draft.agents)
    }
    @Test fun fromPlanDropsUnknownAndFallsBackWhenEmpty() {
        val dropped = TeamDraft.fromPlan(TeamPlan(PlanPick("producer"), listOf(PlanPick("nope"), PlanPick("skeptic")),
            listOf(PlanPick("ghost", attachTo = "skeptic"), PlanPick("web_researcher", attachTo = "nope"))), testLibrary, "m")
        assertEquals(listOf("producer", "skeptic", "web_researcher"), dropped.agents.map { it.catalogId })
        assertEquals("producer", dropped.agents.last().attachTo)
        val leadless = TeamDraft.fromPlan(TeamPlan(PlanPick("nope"), listOf(PlanPick("coder"))), testLibrary, "m")
        assertEquals("Planner returned no usable team; using the starter team.", leadless.note)
        assertEquals(listOf("producer", "coder", "reviewer"), leadless.agents.map { it.catalogId })
        assertTrue(leadless.agents.first().lead)
        val workerLead = TeamDraft.fromPlan(TeamPlan(PlanPick("web_researcher")), testLibrary, "m")
        assertEquals(listOf("producer", "coder", "reviewer"), workerLead.agents.map { it.catalogId })
        val loneLead = TeamDraft.fromPlan(TeamPlan(PlanPick("producer", "starter lead")), testLibrary, "m")
        assertEquals(TeamDraft.EMPTY_PLAN_NOTE, loneLead.note)
        assertEquals(listOf("producer", "coder", "reviewer"), loneLead.agents.map { it.catalogId })
        val offline = TeamDraft.fallback(null, "m", null)
        assertEquals(listOf("Producer", "Coder", "Reviewer"), offline.agents.map { it.name })
    }
    @Test fun removeLeadPromotesFirstMember() {
        val draft = TeamDraft.fallback(testLibrary, "m", null).add(lib("web_researcher"), "w").remove("producer")
        assertEquals(listOf("coder", "reviewer", "web_researcher"), draft.agents.map { it.catalogId })
        assertTrue(draft.agents.first { it.catalogId == "coder" }.lead)
        assertEquals("coder", draft.agents.last().attachTo)
        assertTrue(TeamDraft(emptyList()).add(lib("web_researcher"), "w").agents.isEmpty())
    }
    @Test fun removeMemberReattachesWorkersToLead() {
        val draft = TeamDraft.fromPlan(TeamPlan(PlanPick("producer"), listOf(PlanPick("filter_designer")),
            listOf(PlanPick("datasheet_reader", attachTo = "filter_designer"))), testLibrary, "m").remove("filter_designer")
        assertEquals(listOf("producer", "datasheet_reader"), draft.agents.map { it.catalogId })
        assertEquals("producer", draft.agents.last().attachTo)
        assertTrue(draft.remove("producer").agents.isEmpty())
    }
    @Test fun addIgnoresDuplicatesAndMakeLeadAndSetModel() {
        var draft = TeamDraft.fallback(testLibrary, "m", "note").add(lib("coder"), "x")
        assertEquals(3, draft.agents.size)
        draft = draft.add(lib("skeptic"), "s").makeLead("skeptic").setModel("coder", "fast")
        assertEquals("skeptic", draft.agents.single { it.lead }.catalogId)
        assertEquals("skeptic", draft.agents.first().catalogId)
        assertEquals("fast", draft.agents.first { it.catalogId == "coder" }.model)
        assertEquals("s", draft.agents.first { it.catalogId == "skeptic" }.model)
        assertEquals(draft, draft.makeLead("web_researcher"))
    }
    @Test fun theByHandLaunchSendsTheChosenOutputMiniAppByDefault() {
        val draft = TeamDraft.fallback(null, "m", null)
        assertEquals(deliverableFor("miniapp"), draft.toLaunch("goal", 1.0, 10, Hiring.OFF, 5).deliverable)
        assertEquals(Deliverable("code"), draft.toLaunch("goal", 1.0, 10, Hiring.OFF, 5, output = "code").deliverable)
    }

    @Test fun toLaunchShape() {
        val draft = TeamDraft.fromPlan(TeamPlan(PlanPick("producer"), listOf(PlanPick("filter_designer")),
            listOf(PlanPick("datasheet_reader", attachTo = "filter_designer"), PlanPick("web_researcher", attachTo = "producer"))), testLibrary, "m")
        val launch = draft.toLaunch("  goal ", 2.0, 40, Hiring.CATALOG, 7)
        assertEquals("goal", launch.goal)
        assertEquals(Hiring.CATALOG, launch.hiring)
        assertEquals(7, launch.questionWaitMinutes)
        assertEquals(2.0, launch.maxBudget, 0.0)
        assertEquals(40, launch.maxTurns)
        assertEquals(listOf("producer", "filter_designer"), launch.agents.map { it.catalogId })
        assertEquals(listOf(true, false), launch.agents.map { it.entrypoint })
        assertTrue(launch.agents.all { it.instructions.isEmpty() })
        val tool = launch.agents[1].tools.single()
        assertEquals("openrouter:subagent", tool["type"]!!.jsonPrimitive.content)
        assertEquals("datasheet_reader", tool["catalogId"]!!.jsonPrimitive.content)
        assertEquals("m", tool["model"]!!.jsonPrimitive.content)
        assertEquals("web_researcher", launch.agents[0].tools.single()["catalogId"]!!.jsonPrimitive.content)
    }
    @Test fun vpsVerifierIsAssignedExplicitlyToOneLocalAgent() {
        val library = testLibrary.copy(shellAvailable = true, agents = testLibrary.agents.map {
            if (it.id == "coder" || it.id == "reviewer") it.copy(shellRecommended = true) else it })
        val planned = TeamDraft.fromPlan(TeamPlan(PlanPick("producer"), listOf(PlanPick("coder"), PlanPick("reviewer"))), library, "m")
        assertTrue(planned.agents.none { it.enableShell })
        val singleMember = TeamDraft.fromPlan(TeamPlan(PlanPick("producer"), listOf(PlanPick("coder"))), library, "m")
        val reviewer = library.agents.first { it.id == "reviewer" }
        assertTrue(singleMember.add(reviewer, "m").agents.none { it.enableShell })
        val added = singleMember.setShell("coder", true).add(reviewer, "m")
        assertEquals(listOf("coder"), added.agents.filter { it.enableShell }.map { it.catalogId })
        // Turning it on for one agent turns it off for the rest; workers never get it.
        val moved = added.setShell("producer", true)
        assertEquals(listOf("producer"), moved.agents.filter { it.enableShell }.map { it.catalogId })
        assertEquals(moved, moved.setShell("web_researcher", true))
        assertTrue(moved.setShell("producer", false).agents.none { it.enableShell })
        assertEquals(listOf(true, false, false), moved.toLaunch("goal", 1.0, 10, Hiring.OFF, 5).agents.map { it.enableShell })
    }
}
