package com.example.openrouteragent

import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.example.openrouteragent.data.swarm.*
import com.example.openrouteragent.ui.swarm.SwarmLauncherContent
import com.example.openrouteragent.ui.swarm.SwarmPlanReviewContent
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.TimeUnit

/** The merged launcher: prompt, then the server's plan review (docs/swarm-plan-review.md), with the by-hand team as the fallback. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SwarmPlanReviewFlowTest {
    @get:Rule val compose = createComposeRule()

    private var form by mutableStateOf(LauncherForm(goal = "Make a drone synth"))
    private var team by mutableStateOf<TeamDraft?>(null)
    private var planned: SwarmProposalRequest? = null
    private var suggested: String? = null
    private var launched: SwarmLaunch? = null

    private fun showLauncher(review: PlanReview = PlanReview.Idle, hasKey: Boolean = true, notice: String? = null) {
        compose.setContent {
            OpenRouterAgentTheme {
                SwarmLauncherContent(goals = BUILTIN_GOALS, proposal = Proposal.Idle, draft = team, onDraft = { team = it },
                    form = form, onForm = { form = it }, library = testLibrary, plannerLabel = "planner: m (chat)", defaultModel = "deepseek/v4",
                    hasKey = hasKey, onSuggest = { suggested = it }, onPickModel = {}, onSaveGoal = {}, onDeleteGoal = {}, onLoadLibrary = {},
                    onLaunch = { launched = it }, review = review, notice = notice, onPlan = { planned = it })
            }
        }
    }

    @Test fun planningSendsTheGoalTheLimitsAndTheAgentModel() {
        form = form.copy(budget = "0.75", turns = "9", agentModel = "chosen/model")
        showLauncher()
        compose.onNodeWithText("Plan and review team").performScrollTo().assertIsEnabled().performClick()
        assertEquals(SwarmProposalRequest("Make a drone synth", .75, 9, "chosen/model"), planned)
        assertNull("nothing launches before the review is approved", launched)
    }

    @Test fun miniAppIsTheOutputUntilTheOwnerPicksAnother() {
        showLauncher()
        compose.onNodeWithText("Mini app").performScrollTo().assertIsSelected()
        compose.onNodeWithText("One app you can add to Mini apps and open on this phone.").assertExists()
        compose.onNodeWithText("Website").performScrollTo().performClick()
        assertEquals("website", form.output)
        compose.onNodeWithText("Web files. Several files arrive as a zip you unpack on a computer.").assertExists()
        compose.onNodeWithText("Plan and review team").performScrollTo().performClick()
        assertEquals("website", planned?.outputType)
    }

    @Test fun theByHandLaunchCarriesTheOutput() {
        team = TeamDraft.fromPlan(TeamPlan(PlanPick("producer"), listOf(PlanPick("filter_designer"))), testLibrary, "deepseek/v4")
        showLauncher()
        compose.onNodeWithText("Launch swarm").performScrollTo().performClick()
        assertEquals("miniapp", launched?.deliverable?.type)
        assertNull(launched?.deliverable?.acceptance)
    }

    @Test fun aBuiltInGoalBringsItsOwnOutput() {
        showLauncher()
        compose.onNodeWithText("Choose a goal").performScrollTo().performClick()
        compose.onNodeWithText("Filter Lab").performClick()
        assertEquals("code", form.output)
        compose.onNodeWithText("Code").performScrollTo().assertIsSelected()
    }

    @Test fun planningFallsBackToTheDefaultModelAndNeedsAGoalAndAKey() {
        form = form.copy(goal = "")
        showLauncher()
        compose.onNodeWithText("Plan and review team").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("Describe a goal to plan.").assertExists()
        form = form.copy(goal = "Make a drone synth")
        compose.onNodeWithText("Plan and review team").performScrollTo().assertIsEnabled().performClick()
        assertEquals("deepseek/v4", planned?.defaultModel)
    }

    @Test fun withoutAKeyPlanningIsBlockedAndSaysWhy() {
        showLauncher(hasKey = false)
        compose.onNodeWithText("Plan and review team").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("Add an OpenRouter key to plan the team.").assertExists()
    }

    @Test fun planningStateShowsOnlyWhileTheRequestIsInFlight() {
        var review by mutableStateOf<PlanReview>(PlanReview.Idle)
        compose.setContent {
            OpenRouterAgentTheme {
                SwarmLauncherContent(goals = BUILTIN_GOALS, proposal = Proposal.Idle, draft = null, onDraft = {}, form = form, onForm = { form = it },
                    library = testLibrary, plannerLabel = "p", defaultModel = "deepseek/v4", hasKey = true, onSuggest = {}, onPickModel = {},
                    onSaveGoal = {}, onDeleteGoal = {}, onLoadLibrary = {}, onLaunch = {}, review = review, onPlan = { planned = it })
            }
        }
        compose.onNodeWithText("Planning…").assertDoesNotExist()
        compose.onNodeWithText("Plan and review team").performScrollTo().assertIsEnabled()
        review = PlanReview.Planning
        compose.onNodeWithText("Planning…").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("Plan and review team").assertDoesNotExist()
        compose.onNodeWithText("The swarm server is writing a plan", substring = true).assertExists()
        review = PlanReview.Idle
        compose.onNodeWithText("Planning…").assertDoesNotExist()
        compose.onNodeWithText("The swarm server is writing a plan", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Plan and review team").performScrollTo().assertIsEnabled()
    }

    @Test fun aFailureIsShownPlainlyWithTheNextStep() {
        showLauncher(review = PlanReview.Failed("Planning failed (HTTP 502: model_unavailable). Nothing was launched. Try again, or build the team yourself."))
        compose.onNodeWithText("Planning failed (HTTP 502", substring = true).performScrollTo().assertExists()
        compose.onNodeWithText("Plan and review team").assertIsEnabled()
        // A failure alone doesn't open the by-hand team; it stays one tap away.
        compose.onNodeWithText("Suggest from library").assertDoesNotExist()
        compose.onNodeWithText("Build the team yourself").performScrollTo().performClick()
        compose.onNodeWithText("Suggest from library").performScrollTo().assertExists()
    }

    @Test fun aServerThatCantReviewPlansOpensTheByHandTeam() {
        showLauncher(review = PlanReview.Unsupported)
        compose.onNodeWithText(CANT_REVIEW_PLANS).performScrollTo().assertExists()
        compose.onNodeWithText("Suggest from library").performScrollTo().assertExists()
        compose.onNodeWithText("Launch swarm").performScrollTo().assertIsNotEnabled()
        suggested = null
        compose.onNodeWithText("Suggest from library").performScrollTo().performClick()
        assertEquals("Make a drone synth", suggested)
    }

    @Test fun theByHandTeamStillLaunchesDirectlyWithTheRunSettings() {
        team = TeamDraft.fromPlan(TeamPlan(PlanPick("producer"), listOf(PlanPick("filter_designer"))), testLibrary, "deepseek/v4")
        form = form.copy(hiring = Hiring.INVENT, wait = "20")
        showLauncher()
        compose.onNodeWithText("Launch swarm").performScrollTo().assertIsEnabled().performClick()
        val launch = requireNotNull(launched)
        assertEquals(listOf("producer", "filter_designer"), launch.agents.map { it.catalogId })
        assertEquals(Hiring.INVENT, launch.hiring)
        assertEquals(20, launch.questionWaitMinutes)
        assertNull(launch.proposalId)
    }

    // --- the one-time review ---

    private val proposal = SwarmProposal("p-1", "make me an app", "1. Research. 2. Build.", listOf(
        ProposedAgent("producer", "Producer", "Leads", "Splits the work", isNew = false, catalogId = "producer", entrypoint = true),
        ProposedAgent("ux_writer", "UX Writer", "Copy", "Writes the screen text", isNew = true)))
    private var draft by mutableStateOf(SwarmDraft(SwarmProposalRequest("make me an app", .5, 12, "a/model"), proposal))
    private var started = 0

    private fun showReview(hasKey: Boolean = true, busy: Boolean = false, notice: String? = null) {
        compose.setContent {
            OpenRouterAgentTheme {
                SwarmPlanReviewContent(draft, form, { form = it }, defaultModel = "a/model", hasKey = hasKey, busy = busy, notice = notice,
                    onDraft = { draft = it }, onPickModel = {}, onStartOver = { started++ }, onApprove = { spec, approved ->
                        launched = spec; draft = approved })
            }
        }
    }

    @Test fun reviewMarksExistingAndNewAgentsAndTheLead() {
        showReview()
        compose.onNodeWithText("Review the plan").assertExists()
        compose.onNodeWithText("1. Research. 2. Build.").assertExists()
        compose.onNodeWithText("Existing").performScrollTo().assertExists()
        compose.onNodeWithText("New").performScrollTo().assertExists()
        compose.onNodeWithText("Lead").performScrollTo().assertExists()
        compose.onNodeWithText("Team · 2").assertExists()
    }

    @Test fun approvingLaunchesExactlyTheEditedPlanAndTeam() {
        form = LauncherForm(goal = "make me an app", budget = "1.50", turns = "20", hiring = Hiring.OFF, wait = "5")
        showReview()
        compose.onNode(hasSetTextAction() and hasText("Plan")).performScrollTo().performTextReplacement("Edited plan")
        compose.onNodeWithContentDescription("Remove UX Writer").performScrollTo().performClick()
        compose.onNodeWithText("Approve and launch").performScrollTo().assertIsEnabled().performClick()
        val launch = requireNotNull(launched)
        assertEquals("Edited plan", launch.goal)
        assertEquals(listOf("producer"), launch.agents.map { it.id })
        assertEquals("producer", launch.agents.single().catalogId)
        assertEquals(1.5, launch.maxBudget, 0.0)
        assertEquals(20, launch.maxTurns)
        assertEquals("p-1", launch.proposalId)
        assertEquals("make me an app", launch.originalPrompt)
        assertEquals("a/model", launch.agents.single().model)
        assertEquals(Hiring.OFF, launch.hiring)
        assertEquals(5, launch.questionWaitMinutes)
        // The draft handed back keeps the edits, so a failed launch loses nothing.
        assertEquals("Edited plan", draft.proposal.improvedPlan)
        assertEquals(1, draft.proposal.agents.size)
        assertEquals(1.5, draft.request.maxBudget, 0.0)
    }

    private fun planned(type: String, deliverable: Deliverable?) {
        draft = SwarmDraft(SwarmProposalRequest("make me an app", .5, 12, "a/model", type), proposal.copy(deliverable = deliverable))
    }

    @Test fun switchingTheOutputResetsItsFiles() {
        planned("document", Deliverable("document", "report.md", listOf("report.md")))
        showReview()
        compose.onAllNodes(hasSetTextAction() and hasText("report.md")).assertCountEquals(2)
        // The chips sit in a sideways row, so scroll the sheet to the section first.
        compose.onNodeWithText("Main file").performScrollTo()
        compose.onNodeWithText("Mini app").performClick()
        assertEquals(deliverableFor("miniapp"), draft.proposal.deliverable)
        compose.onAllNodes(hasSetTextAction() and hasText("report.md")).assertCountEquals(0)
        compose.onNode(hasSetTextAction() and hasText(listOf("index.html", "manifest.json").joinToString(System.lineSeparator().takeLast(1)))).assertExists()
        compose.onNodeWithText("The plan was written for a Document. Start over to plan for this output.").assertExists()
        compose.onNodeWithText("Approve and launch").performScrollTo().performClick()
        assertEquals(deliverableFor("miniapp"), launched?.deliverable)
    }

    @Test fun everyRunHasAnOutputEvenWhenTheServerSentNone() {
        planned("miniapp", null)
        showReview()
        compose.onNodeWithText("Remove").assertDoesNotExist()
        compose.onNodeWithText("Approve and launch").performScrollTo().performClick()
        assertEquals(deliverableFor("miniapp"), launched?.deliverable)
    }

    @Test fun addingAnAgentLaunchesItAsNewWithAnIdFromItsName() {
        showReview()
        compose.onNodeWithText("Add agent").performScrollTo().performClick()
        compose.onNode(hasSetTextAction() and hasText("Name")).performTextInput("Sound Tester")
        compose.onNode(hasSetTextAction() and hasText("Role")).performTextInput("Checks the output")
        compose.onNodeWithText("Save").performClick()
        compose.onNodeWithText("Team · 3").assertExists()
        compose.onNodeWithText("Approve and launch").performScrollTo().assertIsEnabled().performClick()
        val added = requireNotNull(launched).agents.last()
        assertEquals("sound_tester", added.id)
        assertEquals(true, added.isNew)
        assertEquals("You are Sound Tester, the Checks the output.", added.instructions)
        assertNull(added.catalogId)
    }

    @Test fun anInvalidNameBlocksApprovalAndSaysWhy() {
        showReview()
        compose.onNodeWithContentDescription("Edit UX Writer").performScrollTo().performClick()
        compose.onNode(hasSetTextAction() and hasText("Name")).performTextReplacement("UX Writer!")
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.onNodeWithText("Cancel").performClick()
        draft = draft.copy(proposal = proposal.copy(agents = listOf(proposal.agents[0], proposal.agents[1].copy(name = "UX Writer!"))))
        compose.onNodeWithText("Approve and launch").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("can only use letters", substring = true).performScrollTo().assertExists()
    }

    @Test fun noAgentsOrNoKeyCannotBeApproved() {
        draft = draft.copy(proposal = proposal.copy(agents = emptyList()))
        showReview()
        compose.onNodeWithText("Approve and launch").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("Add at least one agent.").assertExists()
    }

    @Test fun withoutAKeyApprovalIsBlocked() {
        showReview(hasKey = false)
        compose.onNodeWithText("Approve and launch").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("Add an OpenRouter key to launch.").assertExists()
    }

    @Test fun aFailedLaunchShowsItsNoticeAndStartOverGoesBack() {
        showReview(notice = "Launch was not confirmed. Check server runs before retrying to avoid a duplicate paid run.")
        compose.onNodeWithText("Launch was not confirmed", substring = true).performScrollTo().assertExists()
        compose.onNodeWithText("Start over from your request").performScrollTo().performClick()
        assertEquals(1, started)
    }

    @Test fun skillsShowAsChipsAndCanBeRemovedAndAdded() {
        draft = draft.copy(proposal = proposal.copy(shellAvailable = true, skills = listOf(SwarmSkill("python", "Python", "Writes and runs Python"),
            SwarmSkill("code_review", "Code review", "Reviews diffs"), SwarmSkill("shell", "Sandbox shell", "Automatic", auto = true)),
            agents = listOf(proposal.agents[0].copy(skills = listOf("code_review")), proposal.agents[1].copy(skills = emptyList(), enableShell = true))))
        showReview()
        // The shell agent shows the automatic shell skill, which has no remove control.
        compose.onNodeWithContentDescription("Sandbox shell, added automatically").performScrollTo().assertExists()
        compose.onNodeWithContentDescription("Remove skill Sandbox shell").assertDoesNotExist()
        compose.onNodeWithContentDescription("Remove skill Code review").performScrollTo().performClick()
        assertEquals(emptyList<String>(), draft.proposal.agents[0].skills)
        compose.onAllNodesWithText("Add skill")[0].performScrollTo().performClick()
        compose.onNodeWithText("Writes and runs Python").assertExists()
        compose.onNodeWithText("Python").performClick()
        assertEquals(listOf("python"), draft.proposal.agents[0].skills)
        compose.onNodeWithText("Approve and launch").performScrollTo().assertIsEnabled().performClick()
        val launch = requireNotNull(launched)
        assertEquals(listOf(listOf("python"), emptyList()), launch.agents.map { it.skills })
        assertEquals(listOf(false, true), launch.agents.map { it.enableShell })
    }

    @Test fun givingOneAgentTheShellTakesItFromTheOther() {
        draft = draft.copy(proposal = proposal.copy(shellAvailable = true,
            agents = listOf(proposal.agents[0], proposal.agents[1].copy(enableShell = true))))
        showReview()
        compose.onNodeWithContentDescription("Edit Producer").performScrollTo().performClick()
        compose.onNode(isToggleable() and hasAnyAncestor(isDialog())).performScrollTo().performClick()
        compose.onNodeWithText("Saving turns it off for UX Writer", substring = true).assertExists()
        compose.onNodeWithText("Save").performClick()
        assertEquals(listOf(true, false), draft.proposal.agents.map { it.enableShell })
    }

    // --- the wire and the failure states ---

    private fun withServer(vararg responses: MockResponse, block: (SwarmApiClient, MockWebServer) -> Unit) = MockWebServer().use { server ->
        responses.forEach { server.enqueue(it) }
        block(SwarmApiClient(SwarmServer(server.url("/").toString().trimEnd('/'), "test-secret"), allowHttpForTests = true), server)
    }

    @Test fun proposeCallsTheProposalsEndpointAndDecodesTheAnswer() = withServer(MockResponse().setBody(
        """{"proposalId":"p-7","originalPrompt":"x","improvedPlan":"y","agents":[{"id":"a","name":"A","role":"r","description":"d","isNew":true}]}""")) { api, server ->
        val got = runBlocking { api.propose(SwarmProposalRequest("x", .5, 12, "m/m"), "test-router-key") }
        assertEquals("p-7", got.proposalId)
        assertTrue(got.agents.single().isNew)
        val request = checkNotNull(server.takeRequest(3, TimeUnit.SECONDS))
        assertEquals("/v1/swarms/proposals", request.path)
        assertEquals("test-router-key", request.getHeader("X-OpenRouter-Key"))
        assertEquals("test-secret", request.getHeader("X-Swarm-Dev-Secret"))
    }

    @Test fun aMissingEndpointAndAPlanningFailureAreToldApart() {
        withServer(MockResponse().setResponseCode(404).setBody("""{"error":"not_found"}""")) { api, _ ->
            val e = runCatching { runBlocking { api.propose(SwarmProposalRequest("x"), "k") } }.exceptionOrNull() as SwarmHttpException
            assertEquals(404, e.code)
            assertEquals(PlanReview.Unsupported, planReviewFailure(e))
        }
        withServer(MockResponse().setResponseCode(405)) { api, _ ->
            val e = runCatching { runBlocking { api.propose(SwarmProposalRequest("x"), "k") } }.exceptionOrNull() as SwarmHttpException
            assertEquals(PlanReview.Unsupported, planReviewFailure(e))
        }
        withServer(MockResponse().setResponseCode(502).setBody("""{"error":"proposal_failed","reason":"model_unavailable"}""")) { api, _ ->
            val e = runCatching { runBlocking { api.propose(SwarmProposalRequest("x"), "k") } }.exceptionOrNull() as SwarmHttpException
            assertEquals("proposal_failed", e.error)
            assertEquals("model_unavailable", e.reason)
            val failed = planReviewFailure(e) as PlanReview.Failed
            assertTrue(failed.message, "502" in failed.message && "model_unavailable" in failed.message && "Nothing was launched" in failed.message)
        }
    }

    @Test fun everyFailureNamesWhatHappenedAndThatNothingLaunched() {
        for (e in listOf(SwarmHttpException(400), SwarmHttpException(401), SwarmHttpException(500), IOException("timeout"),
            SerializationException("bad json"), IllegalArgumentException("Connect an OpenRouter key first."), IllegalStateException("x"))) {
            val state = planReviewFailure(e)
            assertTrue("$e -> $state", state is PlanReview.Failed)
            assertTrue((state as PlanReview.Failed).message, "Nothing was launched" in state.message)
        }
        assertNull(PlanReview.Idle.message)
        assertNull(PlanReview.Planning.message)
        assertEquals(CANT_REVIEW_PLANS, PlanReview.Unsupported.message)
    }
}
