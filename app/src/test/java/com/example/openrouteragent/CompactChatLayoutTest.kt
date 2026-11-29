package com.example.openrouteragent

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

class CompactChatLayoutLogicTest {
    private fun tool(id: String) = LiveBlock.ToolCall(id)

    @Test
    fun backToBackToolCallsFormOneRun() {
        val blocks = listOf(LiveBlock.Answer("a"), tool("1"), tool("2"), tool("3"), LiveBlock.Answer("b"), tool("4"))
        assertEquals(listOf(0..0, 1..3, 4..4, 5..5), liveBlockRuns(blocks, absorbThinking = false))
    }

    @Test
    fun hiddenReasoningBetweenToolCallsDoesNotSplitTheRunButTheLiveLineStays() {
        val blocks = listOf(tool("1"), LiveBlock.Thinking("t"), tool("2"), LiveBlock.Thinking("live"))
        assertEquals(listOf(0..2, 3..3), liveBlockRuns(blocks, absorbThinking = true))
        assertEquals(listOf(0..0, 1..1, 2..2, 3..3), liveBlockRuns(blocks, absorbThinking = false))
    }

    @Test
    fun toolGroupSummaryCountsNamesRunningAndFailed() {
        val tools = listOf(
            LiveTool("1", "shell", "completed", null),
            LiveTool("2", "shell", "failed", null),
            LiveTool("3", "web_search", "completed", null),
            LiveTool("4", "shell", "in_progress", null),
        )
        assertEquals("4 tool calls · shell ×3, web_search · 1 running · 1 failed", toolGroupSummary(tools))
    }

    @Test
    fun replyDetailsSummaryJoinsEveryPartOrIsNullWhenThereIsNone() {
        assertNull(replyDetailsSummary(false, 0, emptyList(), 0, 0))
        assertEquals("2 sources · 1 search", replyDetailsSummary(false, 0, emptyList(), 2, 1))
        val step = ShellExecutionStep(containerId = "c", commands = listOf("ls"), results = emptyList(), files = emptyList())
        assertEquals("Reasoning · 1 tool call · 2 sandbox runs · 19 sources · 4 searches",
            replyDetailsSummary(true, 1, listOf(step, step), 19, 4))
    }

    @Test
    fun hubTurnsSettingsTilesOffWhileTheyCannotChange() {
        val tiles = hubSections(toolCount = 1, skillCount = 3, canChangeSettings = false).flatMap { it.tiles }
        assertEquals("1 custom tool", tiles.first { it.destination == HubDestination.Tools }.detail)
        assertEquals("3 skills", tiles.first { it.destination == HubDestination.Skills }.detail)
        assertEquals(false, tiles.first { it.destination == HubDestination.Settings }.enabled)
        assertEquals(true, tiles.first { it.destination == HubDestination.MiniApps }.enabled)
        assertEquals(0, tiles.count { it.destination == HubDestination.AllWorkspaceFiles })
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CompactChatLayoutTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun manyLiveToolCallsFoldIntoOneRowAndTheReplyStaysVisible() {
        val ids = (1..9).map { it.toString() }
        val progress = AgentProgress(
            started = 0L,
            phase = "tools",
            tools = ids.map { LiveTool(it, "shell", if (it == "9") "in_progress" else "completed", "echo $it") },
            timeline = listOf(LiveBlock.Answer("Building the catalog as files.")) + ids.map { LiveBlock.ToolCall(it) },
        )
        composeRule.setContent { OpenRouterAgentTheme { LiveAgentReply(progress) } }

        composeRule.onNodeWithText("Building the catalog as files.").assertIsDisplayed()
        composeRule.onAllNodesWithText("shell · completed").assertCountEquals(0)
        composeRule.onNodeWithText("9 tool calls · shell ×9 · 1 running").performClick()
        composeRule.onAllNodesWithText("shell · completed")[0].assertIsDisplayed()
    }

    @Test
    fun hubOpensEachPlaceFromOneScreen() {
        var opened: HubDestination? = null
        composeRule.setContent {
            OpenRouterAgentTheme {
                ToolHubSheet(hubSections(0, 0, canChangeSettings = false), onOpen = { opened = it }, onDismiss = {})
            }
        }
        composeRule.onNodeWithText("Mini apps").performClick()
        assertEquals(HubDestination.MiniApps, opened)
        composeRule.onNodeWithText("Settings").performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun modelPickerHasAKeyButton() {
        var keys = 0
        composeRule.setContent {
            OpenRouterAgentTheme {
                ModelPicker(emptyList(), null, false, false, null, {}, {}, onOpenKeys = { keys++ }) {}
            }
        }
        composeRule.onNodeWithText("API key").performClick()
        assertEquals(1, keys)
    }
}
