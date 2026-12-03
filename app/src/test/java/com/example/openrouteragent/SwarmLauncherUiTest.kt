package com.example.openrouteragent

import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.example.openrouteragent.data.swarm.*
import com.example.openrouteragent.ui.swarm.SwarmLauncherContent
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SwarmLauncherUiTest {
    @get:Rule val compose = createComposeRule()

    private var launched: SwarmLaunch? = null
    private var draft by mutableStateOf<TeamDraft?>(null)
    private var proposed: String? = null

    private var form by mutableStateOf(LauncherForm())
    private var open by mutableStateOf(true)

    private fun show(hasKey: Boolean = true) {
        val plan = TeamPlan(PlanPick("producer", "starter lead"), listOf(PlanPick("filter_designer", "80% match")))
        val ready = TeamDraft.fromPlan(plan, testLibrary, "deepseek/v4")
        draft = ready
        compose.setContent {
            OpenRouterAgentTheme {
                if (open) SwarmLauncherContent(goals = BUILTIN_GOALS, proposal = Proposal.Ready(ready), draft = draft, onDraft = { draft = it },
                    form = form, onForm = { form = it },
                    library = testLibrary, plannerLabel = "planner: deepseek/v4 (chat)", defaultModel = "deepseek/v4", hasKey = hasKey,
                    onSuggest = { proposed = it }, onPickModel = {}, onSaveGoal = {}, onDeleteGoal = {}, onLoadLibrary = {},
                    onLaunch = { launched = it })
            }
        }
    }

    @Test fun closingAndReopeningKeepsTheGoalAndTeam() {
        show()
        compose.onNode(hasSetTextAction() and hasText("Goal")).performScrollTo().performTextInput("Keep me")
        compose.onNodeWithContentDescription("Remove Filter Designer").performScrollTo().performClick()
        open = false; compose.waitForIdle()
        open = true; compose.waitForIdle()
        compose.onNodeWithText("Keep me").assertExists()
        compose.onNodeWithText("Filter Designer").assertDoesNotExist()
    }

    @Test fun presetFillsGoalAndLaunchEmitsLibraryTeam() {
        show()
        compose.onNodeWithText("Launch swarm").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("Choose a goal").performScrollTo().performClick()
        compose.onNodeWithText("Filter Lab").performClick()
        compose.onNodeWithText(BUILTIN_GOALS.first().goal).assertExists()
        compose.onNodeWithText("Launch swarm").performScrollTo().assertIsEnabled().performClick()
        val launch = requireNotNull(launched)
        assertEquals(Hiring.CATALOG, launch.hiring)
        assertEquals(listOf("producer", "filter_designer"), launch.agents.map { it.catalogId })
        assertEquals(listOf(true, false), launch.agents.map { it.entrypoint })
        assertEquals(BUILTIN_GOALS.first().goal, launch.goal)
    }

    @Test fun removingLeadPromotesNextMember() {
        show()
        compose.onNodeWithContentDescription("Remove Producer").performScrollTo().performClick()
        assertEquals("filter_designer", draft!!.lead!!.catalogId)
        compose.onNodeWithText("Filter Designer").assertExists()
        compose.onNodeWithText("Producer").assertDoesNotExist()
    }

    @Test fun proposeSendsGoal() {
        show()
        compose.onNode(hasSetTextAction() and hasText("Goal")).performScrollTo().performTextInput("Make a drone synth")
        compose.onNodeWithText("Suggest from library").performScrollTo().performClick()
        assertEquals("Make a drone synth", proposed)
    }

    @Test fun launchNeedsKey() {
        show(hasKey = false)
        compose.onNode(hasSetTextAction() and hasText("Goal")).performScrollTo().performTextInput("Make a drone synth")
        compose.onNodeWithText("Launch swarm").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("Add an OpenRouter key to launch.").assertExists()
    }
}
