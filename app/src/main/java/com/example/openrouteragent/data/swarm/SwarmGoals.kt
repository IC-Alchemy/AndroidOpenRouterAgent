package com.example.openrouteragent.data.swarm

import com.example.openrouteragent.AgentConfig
import com.example.openrouteragent.DEFAULT_DECISION_MODEL
import kotlinx.serialization.Serializable

/** A reusable goal with its run settings. The team is proposed fresh each time, so it isn't saved. */
@Serializable data class SwarmGoal(val title: String, val goal: String, val budget: Double = 2.0, val turns: Int = 40,
    val hiring: Hiring = Hiring.CATALOG, val questionWaitMinutes: Int = 10, val builtIn: Boolean = false,
    /** One of [DELIVERABLE_TYPES]. */
    val output: String = DEFAULT_OUTPUT)

val BUILTIN_GOALS: List<SwarmGoal> = listOf(
    SwarmGoal("Filter Lab", "Design a resonant state-variable filter for the RP2350 at 48 kHz: give stable coefficient maths up to " +
        "self-oscillation, write block-processed C++ that fits the real-time priority ladder, and add host-side tests that prove " +
        "the response and stability.", builtIn = true, output = "code"),
    SwarmGoal("Endless Rise", "Build an endless rising tone (a Shepard–Risset glissando): explain why it seems to rise forever, " +
        "choose the spectral envelope and partial spacing, and write a small runnable generator plus a matching visual that " +
        "loops seamlessly.", builtIn = true),
    SwarmGoal("Painting → Wavetable", "Turn a painting into a playable wavetable: define how colour, brightness and texture map to " +
        "harmonics, write code that converts an image into band-limited single-cycle frames, and suggest three patches that " +
        "show it off.", builtIn = true),
    SwarmGoal("Euclidean Groove Engine", "Design a Euclidean and probability rhythm engine for a hardware sequencer: the algorithms, " +
        "swing and polymeter, constant-time per-tick data structures, and a C++ implementation with tests.", builtIn = true, output = "code"),
    SwarmGoal("Module Pitch", "Pitch a new Eurorack module: the concept, a panel and CV/gate spec with HP and power, the firmware " +
        "architecture, and launch copy in the IC Alchemy voice.", builtIn = true, output = "document"),
)

/** Built-ins first; a saved goal with a built-in's title replaces it in place, other saved goals follow. */
fun mergeGoals(saved: List<SwarmGoal>): List<SwarmGoal> {
    val byTitle = saved.associateBy { it.title }
    return BUILTIN_GOALS.map { byTitle[it.title] ?: it } + saved.filter { s -> BUILTIN_GOALS.none { it.title == s.title } }
}

/**
 * The Decisions model plans when the owner has Decisions on and the swarm runs on OpenRouter (Decisions is OpenRouter's);
 * otherwise the swarm's chat model does.
 */
fun plannerFor(config: AgentConfig, chatModel: String): PlannerChoice =
    if (config.decisionsTool && config.apiKey.isNotBlank() && SwarmProvider.forConfig(config).isOpenRouter)
        PlannerChoice("decision", config.decisionModel.ifBlank { DEFAULT_DECISION_MODEL })
    else PlannerChoice("chat", chatModel)
