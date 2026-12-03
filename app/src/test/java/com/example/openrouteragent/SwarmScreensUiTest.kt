package com.example.openrouteragent

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.example.openrouteragent.data.swarm.*
import com.example.openrouteragent.ui.swarm.*
import kotlinx.serialization.json.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SwarmScreensUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun bannerShowsMostUrgentQuestionFirstAndOpensItsAgent() {
        var opened: String? = null
        val pending = listOf(HumanInput("lead", "Fyi thing?", requestId = "3", urgency = "fyi", assumption = "x"),
            HumanInput("peer", "Which bus?", requestId = "5", urgency = "critical"))
        compose.setContent { OpenRouterAgentTheme { SwarmQuestionsBanner(pending, mapOf("lead" to "Producer", "peer" to "Skeptic"), { opened = it }) } }
        compose.onNodeWithText("Which bus?").assertExists()
        compose.onNodeWithText("Swarm paused").assertExists()
        compose.onNodeWithText("+1").assertExists()
        compose.onNodeWithText("Which bus?").performClick()
        assertEquals("peer", opened)
    }

    @Test fun timelineIsAReadableFeedThatRewindsOnTap() {
        var replay: Int? = -1
        val events = listOf(
            SwarmEvent(10, EventType.SPAWN, 1_000, "lead", buildJsonObject { putJsonObject("node") { put("id", "lead"); put("name", "Producer") } }),
            SwarmEvent(11, EventType.TOKEN_DELTA, 2_000, "lead", buildJsonObject { put("delta", "x") }),
            SwarmEvent(12, EventType.MSG_SENT, 3_000, "lead", buildJsonObject { putJsonObject("message") {
                put("from", "lead"); put("to", "HUMAN"); put("subject", "Hello"); put("text", "hi") } }),
        )
        var state = SwarmReducer.hydrate(SwarmSnapshot(SwarmRun("r"), nodes = listOf(SwarmNode("lead", "Producer")), lastEventId = 12))
        events.forEach { state = SwarmReducer.accept(state, it) }
        compose.setContent { OpenRouterAgentTheme { SwarmTimelineView(state) { replay = it } } }
        compose.onNodeWithText("Producer joined").assertExists()
        compose.onNodeWithText("Producer → You · Hello").assertExists().performClick()
        assertEquals(3, replay)
        compose.onNodeWithText("Replay begins", substring = true).assertDoesNotExist()
        compose.onNodeWithText("event 3 of 3", substring = true).assertExists()
    }

    @Test fun statsShowHeadlineNumbersAndBoard() {
        val snap = SwarmSnapshot(SwarmRun("r", spent = .25, maxBudget = 2.0), nodes = listOf(SwarmNode("lead", "Producer", costUsd = .25, promptTokens = 1200)),
            blackboard = listOf(BlackboardItem("b", "ARTIFACT", "final-summary", "# Done", ownerNodeId = "lead")))
        compose.setContent { OpenRouterAgentTheme { SwarmAnalyticsView(snap) } }
        compose.onAllNodesWithText("$0.250").onFirst().assertExists()
        compose.onNodeWithText("final-summary").performScrollTo().assertExists()
    }

    @Test fun inspectorShowsChatStyleActivityAndKeepsControlsWhileAQuestionIsOpen() {
        val lead = SwarmNode("lead", "Producer", model = "m/x", state = NodeState.THINKING)
        val events = listOf(
            SwarmEvent(1, EventType.TOOL_START, 1, "lead", buildJsonObject { put("name", "openrouter:responses"); put("turn", 1) }),
            SwarmEvent(2, EventType.TOKEN_DELTA, 2, "lead", buildJsonObject { put("delta", "Planning the filter.") }),
            SwarmEvent(3, EventType.TOOL_START, 3, "lead", buildJsonObject { put("name", "board_write_artifact"); put("callId", "c1")
                put("args", """{"key":"plan","title":"Plan"}""") }),
            SwarmEvent(4, EventType.TOOL_END, 4, "lead", buildJsonObject { put("name", "board_write_artifact"); put("callId", "c1"); put("success", true) }),
        )
        val snap = SwarmSnapshot(SwarmRun("r"), nodes = listOf(lead), lastEventId = 4,
            pending = listOf(HumanInput("lead", "Colour?", requestId = "9", urgency = "fyi", assumption = "blue")))
        val actions = mutableListOf<SwarmInterject>()
        compose.setContent { OpenRouterAgentTheme { InspectorBody(snap, events, "lead", null, readOnly = false, busy = false, notice = null,
            onAction = { actions += it }, onPickModel = {}, onStop = {}, onOpenItem = {}) } }
        compose.onNodeWithText("Planning the filter.").assertExists()
        compose.onNodeWithText("Write artifact · completed").assertExists()
        compose.onNodeWithText("TOOL_START", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Colour?").assertExists()
        compose.onNodeWithText("Pause").assertExists().performClick()
        compose.onNodeWithText("Stop").assertExists()
        assertEquals(SwarmInterject("PAUSE_NODE", "lead"), actions.single())
    }

    @Test fun runBarIsOneDenseRowWithIconControls() {
        var paused = 0; var stopped = 0
        val live = SwarmSnapshot(SwarmRun("r", "RUNNING", spent = .304, maxBudget = 4.0, totalTokens = 1_600_000),
            nodes = listOf(SwarmNode("a", "A", state = NodeState.THINKING), SwarmNode("b", "B", state = NodeState.TOOL_CALL)), lastEventId = 5)
        compose.setContent { OpenRouterAgentTheme { RunBar(SwarmUiState(live, connected = true), live, running = true, busy = false,
            onPauseToggle = { paused++ }, onStop = { stopped++ }, onNew = {}) } }
        val height = compose.onNodeWithTag("swarm-run-bar").getUnclippedBoundsInRoot().height
        assertTrue("run bar is $height tall", height <= 64.dp)
        compose.onNodeWithText("$0.30 / $4.00").assertExists()
        compose.onNodeWithText("2 working", substring = true).assertExists()
        compose.onNodeWithContentDescription("Pause all").assertHeightIsAtLeast(48.dp).performClick()
        compose.onNodeWithContentDescription("Stop swarm").assertHeightIsAtLeast(48.dp).performClick()
        assertEquals(1, paused); assertEquals(1, stopped)
    }

    @Test fun endedRunSaysWhyInPlainWordsAndOffersContinue() {
        var continued = 0
        val run = SwarmRun("r", "ERROR", maxBudget = 4.0, spent = .51, reason = "upstream_http_429", resumable = true)
        val live = SwarmSnapshot(run, lastEventId = 9)
        compose.setContent { OpenRouterAgentTheme { RunBar(SwarmUiState(live), live, running = false, busy = false,
            onPauseToggle = {}, onStop = {}, onNew = {}, onContinue = { continued++ }) } }
        compose.onNodeWithText("rate-limited", substring = true).assertExists()
        compose.onNodeWithText("Continue").assertHeightIsAtLeast(48.dp).performClick()
        assertEquals(1, continued)
    }

    @Test fun runsWithoutSavedHistorySayTheyCantContinue() {
        val live = SwarmSnapshot(SwarmRun("r", "ERROR", reason = "upstream_http_429", resumable = false), lastEventId = 9)
        compose.setContent { OpenRouterAgentTheme { RunBar(SwarmUiState(live), live, running = false, busy = false,
            onPauseToggle = {}, onStop = {}, onNew = {}, onContinue = {}) } }
        compose.onNodeWithText("Continue").assertDoesNotExist()
        compose.onNodeWithText("can't be continued", substring = true).assertExists()
    }

    @Test fun continueSheetPrefillsARaisedBudgetWhenTheBudgetRanOut() {
        var sent: ContinueRequest? = null
        val run = SwarmRun("r", "ERROR", maxBudget = 4.0, spent = 4.01, maxTurns = 12, reason = "budget_exhausted", resumable = true)
        compose.setContent { OpenRouterAgentTheme { ContinueContent(run, defaultBackup = "deepseek/v4", busy = false, onPickBackup = { "" },
            onSubmit = { sent = it }) } }
        compose.onNodeWithText("8.00").assertExists()
        compose.onNodeWithText("Continue run").performScrollTo().performClick()
        assertEquals(ContinueRequest(maxBudget = 8.0, maxTurns = 12, backupModel = "deepseek/v4", message = null), sent)
    }

    @Test fun agentRetryShowsARealCountdownAndFallbackShowsWhoAnswered() {
        val node = SwarmNode("lead", "Producer", state = NodeState.IDLE, retry = RetryInfo(1, 30_000, 429, System.currentTimeMillis() + 30_000),
            answeredBy = "b/backup")
        val snap = SwarmSnapshot(SwarmRun("r"), nodes = listOf(node), lastEventId = 3)
        compose.setContent { OpenRouterAgentTheme { InspectorBody(snap, emptyList(), "lead", null, readOnly = false, busy = false, notice = null,
            onAction = {}, onPickModel = {}, onStop = {}, onOpenItem = {}) } }
        compose.onNodeWithText("Rate limited — retrying in", substring = true).assertExists()
        compose.onNodeWithText("answered by b/backup", substring = true).assertExists()
    }

    @Test fun trafficAnimatesOnlyRealEventsThatArriveLive() {
        val msg = SwarmEvent(20, EventType.MSG_SENT, 10_000, "a", buildJsonObject { putJsonObject("message") { put("from", "a"); put("to", "b") } })
        assertNull("history loaded at mount is not new traffic", liveTraffic(listOf(msg), seenUpTo = 20, now = 10_100, connected = true))
        assertEquals(msg, liveTraffic(listOf(msg), seenUpTo = 19, now = 10_100, connected = true))
        assertNull("old events replayed late are not live", liveTraffic(listOf(msg), seenUpTo = 19, now = 30_000, connected = true))
        assertNull("nothing animates while disconnected", liveTraffic(listOf(msg), seenUpTo = 19, now = 10_100, connected = false))
    }

    @Test fun continueSheetKeepsTheRunsBackupAndACompletedRunNeedsANote() {
        var sent: ContinueRequest? = null
        val run = SwarmRun("r", "COMPLETED", maxBudget = 2.0, spent = .5, maxTurns = 12, reason = "quiescent", resumable = true, backupModel = null)
        compose.setContent { OpenRouterAgentTheme { ContinueContent(run, defaultBackup = run.backupModel.orEmpty(), busy = false, onPickBackup = {},
            onSubmit = { sent = it }) } }
        compose.onNodeWithText("None").assertExists()
        compose.onNodeWithText("Continue run").performScrollTo().assertIsNotEnabled()
        compose.onNode(hasSetTextAction() and hasText("Note to the lead", substring = true)).performScrollTo().performTextInput("Now add tests")
        compose.onNodeWithText("Continue run").performScrollTo().assertIsEnabled().performClick()
        assertEquals(ContinueRequest(maxBudget = 2.0, maxTurns = 12, backupModel = "", message = "Now add tests"), sent)
        assertFalse(plainReason("upstream_http_429", retried = false).contains("retries"))
    }
}
