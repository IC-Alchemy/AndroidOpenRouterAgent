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
        compose.onNodeWithText("2 active", substring = true).assertExists()
        compose.onNodeWithContentDescription("Pause all").assertHeightIsAtLeast(48.dp).performClick()
        compose.onNodeWithContentDescription("Stop swarm").assertHeightIsAtLeast(48.dp).performClick()
        assertEquals(1, paused); assertEquals(1, stopped)
    }
}
