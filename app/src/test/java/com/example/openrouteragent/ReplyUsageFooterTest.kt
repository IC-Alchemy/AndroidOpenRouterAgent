package com.example.openrouteragent

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

class ReplyUsageSummaryTest {
    private val usage = TokenUsage(
        inputTokens = 9039,
        outputTokens = 630,
        totalTokens = 9669,
        cost = 0.0004,
        reasoningTokens = 412,
    )

    @Test
    fun summaryIsJustTheCost() {
        assertEquals("$0.0004", replyUsageSummary(usage))
    }

    @Test
    fun summaryFallsBackToTokenTotalWithoutCost() {
        assertEquals("9669 tokens", replyUsageSummary(usage.copy(cost = null)))
    }

    @Test
    fun summaryIsDashWithoutUsage() {
        assertEquals("–", replyUsageSummary(null))
    }

    @Test
    fun detailsListModelTokensReasoningAndCost() {
        assertEquals(
            listOf(
                "Model: tencent/hy4-flash",
                "Tokens: 9669 total · 9039 in / 630 out",
                "Reasoning: 412 tokens",
                "Cost: $0.0004",
            ),
            replyUsageDetails("tencent/hy4-flash", usage),
        )
    }

    @Test
    fun detailsIncludeCachedAndSkipBlankModel() {
        val details = replyUsageDetails(" ", usage.copy(cachedTokens = 8000, reasoningTokens = 0, cost = null))
        assertEquals(
            listOf("Tokens: 9669 total · 9039 in / 630 out", "Cached: 8000 tokens"),
            details,
        )
    }

    @Test
    fun detailsAreEmptyWithoutModelOrUsage() {
        assertTrue(replyUsageDetails(null, null).isEmpty())
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReplyUsageFooterTest {
    @get:Rule
    val composeRule = createComposeRule()

    private fun show(entry: ChatEntry, headerFields: List<String> = DEFAULT_REPLY_HEADER_FIELDS) {
        composeRule.setContent {
            OpenRouterAgentTheme {
                AgentResponseCard(entry = entry, onCopyText = {}, onFileClick = { _, _ -> },
                    headerFields = headerFields)
            }
        }
    }

    @Test
    fun headerShowsModelAndCostWhileDetailsHoldsTheUsageLines() {
        show(
            ChatEntry(
                id = "r1", isUser = false, text = "Answer",
                modelUsed = "tencent/hy4-flash",
                usage = TokenUsage(9039, 630, 9669, cost = 0.0004, reasoningTokens = 412),
            )
        )

        composeRule.onNodeWithText("hy4-flash").assertIsDisplayed()
        composeRule.onNodeWithText("$0.0004").assertIsDisplayed()
        composeRule.onNodeWithText("Model: tencent/hy4-flash").assertDoesNotExist()
        composeRule.onNodeWithText("Reasoning: 412 tokens").assertDoesNotExist()

        composeRule.onNodeWithText("Details").performClick()
        composeRule.onNodeWithText("Model: tencent/hy4-flash").assertIsDisplayed()
        composeRule.onNodeWithText("Tokens: 9669 total · 9039 in / 630 out").assertIsDisplayed()
        composeRule.onNodeWithText("Reasoning: 412 tokens").assertIsDisplayed()
        composeRule.onNodeWithText("Cost: $0.0004").assertIsDisplayed()

        composeRule.onNodeWithText("Details").performClick()
        composeRule.onNodeWithText("Model: tencent/hy4-flash").assertDoesNotExist()
    }

    @Test
    fun theChosenHeaderFieldsReplaceTheDefaultOnes() {
        var headerFields by mutableStateOf(DEFAULT_REPLY_HEADER_FIELDS)
        composeRule.setContent {
            OpenRouterAgentTheme {
                AgentResponseCard(
                    entry = ChatEntry(id = "r2", isUser = false, text = "Answer", usage = TokenUsage(100, 20, 120)),
                    onCopyText = {},
                    onFileClick = { _, _ -> },
                    headerFields = headerFields,
                )
            }
        }
        composeRule.onNodeWithText("120 tok").assertDoesNotExist()

        composeRule.runOnIdle { headerFields = listOf(ReplyHeaderField.TotalTokens.key) }
        composeRule.onNodeWithText("120 tok").assertIsDisplayed()
    }

    @Test
    fun detailsHaveNoUsageLinesWithoutModelOrUsage() {
        show(ChatEntry(id = "r3", isUser = false, text = "Answer"))
        composeRule.onNodeWithText("Details").performClick()
        composeRule.onAllNodes(hasText("Tokens:", substring = true)).assertCountEquals(0)
    }
}
