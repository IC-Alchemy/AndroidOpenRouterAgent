package com.example.openrouteragent

import android.app.Application
import android.os.Looper
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The Conversation mode screen on a phone: what the setup asks for, what a reply looks like, and the fact that a setup
 * that cannot run says why instead of sending anything.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConversationModeUiTest {
    @get:Rule
    val composeRule = createComposeRule()

    private fun viewModel(): AgentViewModel {
        val vm = AgentViewModel(
            application = ApplicationProvider.getApplicationContext<Application>(),
            textModerator = null,
            reportClient = ModerationReportClient(endpointUrl = ""),
        )
        val deadline = System.currentTimeMillis() + 5_000L
        while (vm.isLoading && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        return vm
    }

    private fun screen(vm: AgentViewModel) {
        composeRule.setContent { OpenRouterAgentTheme { ConversationModeScreen(vm, onVoice = {}) } }
    }

    @Test
    fun theSetupAsksForTwoModelsAndALimit() {
        val vm = viewModel()
        vm.openConversation()
        screen(vm)

        composeRule.onNodeWithText("Conversation mode").assertIsDisplayed()
        composeRule.onNodeWithText("LLM 1").assertIsDisplayed()
        // The setup scrolls on a phone, so the rest of the form is reached by scrolling rather than being on screen.
        composeRule.onNodeWithText("LLM 2").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Maximum turns").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Maximum seconds").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Start conversation").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun aSidePicksItsModelFromTheAppsOwnModelList() {
        val vm = viewModel()
        vm.openConversation()
        screen(vm)

        composeRule.onAllNodesWithText("Choose a model").assertCountEquals(2)
        composeRule.onAllNodesWithText("Choose a model")[0].performScrollTo().performClick()
        // The app's model picker opens for the side that was tapped, rather than a second list of its own.
        composeRule.onNodeWithText("Model for LLM 1").assertIsDisplayed()
    }

    @Test
    fun aSetupThatCannotRunSaysWhyRatherThanSending() {
        val vm = viewModel()
        vm.openConversation()
        // Keys and models are missing, so the run can't start: the reason is shown where the topic is written.
        vm.conversation.topic = "A topic"
        vm.conversation.maxTurnsText = "2"
        screen(vm)

        composeRule.onNodeWithText("Start conversation").performScrollTo().performClick()
        composeRule.onNodeWithText("Choose a model for each side.").assertIsDisplayed()
        // Nothing was sent, so the mode stays on the setup rather than opening an empty transcript.
        composeRule.onAllNodesWithText("Nothing yet. Write the topic in the message box below and send to start.")
            .assertCountEquals(0)
    }

    @Test
    fun aReplyNamesItsSideItsModelAndItsTurn() {
        composeRule.setContent {
            OpenRouterAgentTheme {
                ConversationTurnCard(
                    ConversationTurn(side = 1, turn = 3, text = "The reply words", model = "vendor/two"),
                    renderMarkdown = false,
                )
            }
        }

        composeRule.onNodeWithText("LLM 2").assertIsDisplayed()
        composeRule.onNodeWithText("vendor/two").assertIsDisplayed()
        composeRule.onNodeWithText("Turn 3").assertIsDisplayed()
        composeRule.onNodeWithText("The reply words").assertIsDisplayed()
    }

    @Test
    fun aStoppedReplyKeepsWhatItManagedToWrite() {
        composeRule.setContent {
            OpenRouterAgentTheme {
                ConversationTurnCard(
                    ConversationTurn(side = 0, turn = 1, text = "Half a thought", model = "vendor/one",
                        notice = "Stopped before the reply finished."),
                    renderMarkdown = false,
                )
            }
        }

        composeRule.onNodeWithText("Half a thought").assertIsDisplayed()
        composeRule.onNodeWithText("Stopped before the reply finished.").assertIsDisplayed()
    }
}
