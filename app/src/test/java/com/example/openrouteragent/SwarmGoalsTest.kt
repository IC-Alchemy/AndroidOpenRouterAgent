package com.example.openrouteragent

import androidx.test.core.app.ApplicationProvider
import android.app.Application
import com.example.openrouteragent.data.swarm.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SwarmGoalsTest {
    @Test fun goalsSavedBeforeOutputLoadAsMiniApp() =
        assertEquals("miniapp", swarmJson.decodeFromString<SwarmGoal>("""{"title":"t","goal":"g"}""").output)

    @Test fun builtInGoalsPresetTheirNaturalOutput() =
        assertEquals(listOf("code", "miniapp", "miniapp", "code", "document"), BUILTIN_GOALS.map { it.output })

    @Test fun goalsRoundTrip() {
        val storage = testAgentStorage(ApplicationProvider.getApplicationContext<Application>())
        assertEquals(emptyList<SwarmGoal>(), storage.loadSwarmGoals())
        val goals = listOf(SwarmGoal("Mine", "Do a thing", 1.5, 30, Hiring.INVENT, 5), SwarmGoal("Other", "x"))
        storage.saveSwarmGoals(goals)
        assertEquals(goals, storage.loadSwarmGoals())
    }
    @Test fun builtInsHaveFiveTitles() {
        assertEquals(listOf("Filter Lab", "Endless Rise", "Painting → Wavetable", "Euclidean Groove Engine", "Module Pitch"), BUILTIN_GOALS.map { it.title })
        assertTrue(BUILTIN_GOALS.all { it.builtIn && it.goal.length > 80 && it.hiring == Hiring.CATALOG })
    }
    @Test fun plannerUsesDecisionModelOnlyWhenEnabled() {
        val chat = "deepseek/deepseek-v4-flash"
        assertEquals(PlannerChoice("chat", chat), plannerFor(AgentConfig(apiKey = "k"), chat))
        assertEquals(PlannerChoice("decision", DEFAULT_DECISION_MODEL), plannerFor(AgentConfig(apiKey = "k", decisionsTool = true), chat))
        assertEquals(PlannerChoice("decision", "x/y"), plannerFor(AgentConfig(apiKey = "k", decisionsTool = true, decisionModel = "x/y"), chat))
        assertEquals(PlannerChoice("chat", chat), plannerFor(AgentConfig(decisionsTool = true), chat))
    }
    @Test fun mergedGoalsPutUserGoalsAfterBuiltInsAndReplaceByTitle() {
        val saved = listOf(SwarmGoal("Mine", "x"), SwarmGoal("Filter Lab", "user override"))
        val merged = mergeGoals(saved)
        assertEquals(BUILTIN_GOALS.size + 1, merged.size)
        assertEquals("Mine", merged.last().title)
        assertEquals("user override", merged.first { it.title == "Filter Lab" }.goal)
    }
}
