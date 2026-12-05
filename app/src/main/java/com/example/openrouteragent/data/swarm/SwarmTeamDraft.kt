package com.example.openrouteragent.data.swarm

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** One agent on the team being approved. [attachTo] set means a hosted worker attached to that local agent. */
data class DraftAgent(val catalogId: String, val name: String, val model: String, val why: String = "",
    val lead: Boolean = false, val attachTo: String? = null, val enableShell: Boolean = false) {
    val isWorker: Boolean get() = attachTo != null
}

/** The proposed team, edited on the phone before launch. Pure: every change returns a new draft. */
data class TeamDraft(val agents: List<DraftAgent>, val note: String? = null) {
    val lead: DraftAgent? get() = agents.firstOrNull { it.lead }
    val locals: List<DraftAgent> get() = agents.filterNot { it.isWorker }
    fun workersOf(catalogId: String): List<DraftAgent> = agents.filter { it.attachTo == catalogId }

    /**
     * Workers attach to the lead; a local agent becomes lead when the team has none. Duplicates are ignored. A newcomer that
     * recommends the shell gets it only while nobody else has it, since one agent per run may use the shell.
     */
    fun add(entry: LibraryAgent, model: String, shellAvailable: Boolean = false): TeamDraft {
        if (agents.any { it.catalogId == entry.id }) return this
        val agent = if (entry.kind == "worker") {
            DraftAgent(entry.id, entry.name, model, attachTo = lead?.catalogId ?: return this)
        } else DraftAgent(entry.id, entry.name, model, lead = lead == null,
            enableShell = shellAvailable && entry.shellRecommended && agents.none { it.enableShell })
        return copy(agents = ordered(agents + agent))
    }

    /** Removing the lead promotes the first member; workers of a removed agent move to the (new) lead. */
    fun remove(catalogId: String): TeamDraft {
        val removed = agents.firstOrNull { it.catalogId == catalogId } ?: return this
        var rest = agents.filterNot { it.catalogId == catalogId }
        if (removed.lead) rest.firstOrNull { !it.isWorker }?.let { next -> rest = rest.map { if (it == next) it.copy(lead = true) else it } }
        val newLead = rest.firstOrNull { it.lead }?.catalogId
        rest = rest.mapNotNull { a -> if (a.attachTo != catalogId) a else newLead?.let { a.copy(attachTo = it) } }
        return copy(agents = ordered(rest))
    }

    fun setModel(catalogId: String, model: String): TeamDraft =
        copy(agents = agents.map { if (it.catalogId == catalogId) it.copy(model = model) else it })

    /** Turning the shell on for one local agent turns it off for every other one: one agent per run may use the shell. */
    fun setShell(catalogId: String, enabled: Boolean): TeamDraft {
        if (agents.none { it.catalogId == catalogId && !it.isWorker }) return this
        return copy(agents = agents.map {
            when {
                it.catalogId == catalogId -> it.copy(enableShell = enabled)
                enabled && it.enableShell -> it.copy(enableShell = false)
                else -> it
            }
        })
    }

    fun makeLead(catalogId: String): TeamDraft {
        val target = agents.firstOrNull { it.catalogId == catalogId } ?: return this
        if (target.isWorker || target.lead) return this
        return copy(agents = ordered(agents.map { it.copy(lead = it.catalogId == catalogId) }))
    }

    /** Library agents launch by catalogId; the server fills in their prompts. Workers ride under their agent's tools. */
    fun toLaunch(goal: String, budget: Double, turns: Int, hiring: Hiring, waitMinutes: Int, backupModel: String? = null,
        output: String = DEFAULT_OUTPUT): SwarmLaunch =
        SwarmLaunch(goal.trim(), budget, turns, locals.map { a ->
            SwarmAgentSpec(a.catalogId, a.name, a.model, entrypoint = a.lead, instructions = "", catalogId = a.catalogId,
                initialTask = a.why.takeUnless { it.isBlank() || it.endsWith("% match") || it.startsWith("starter ") }
                    ?.take(2000) ?: "Begin your part of the goal using your library role. Deliver one useful result and report to the lead.",
                enableShell = a.enableShell,
                tools = workersOf(a.catalogId).map { w -> buildJsonObject {
                    put("type", "openrouter:subagent"); put("catalogId", w.catalogId); put("model", w.model)
                } })
        }, hiring, waitMinutes, backupModel?.takeIf { it.isNotBlank() }, deliverable = deliverableFor(output))

    companion object {
        const val EMPTY_PLAN_NOTE = "Planner returned no usable team; using the starter team."
        private val STARTER = listOf("producer" to "Producer", "coder" to "Coder", "reviewer" to "Reviewer")

        /** Lead first, then members, then workers, each in their existing order. */
        private fun ordered(list: List<DraftAgent>) = list.filter { it.lead } + list.filter { !it.lead && !it.isWorker } + list.filter { it.isWorker }

        fun fromPlan(plan: TeamPlan, library: SwarmLibrary, model: String): TeamDraft {
            val byId = library.agents.associateBy { it.id }
            val leadEntry = byId[plan.lead.id]?.takeIf { it.kind == "local" }
                ?: return fallback(library, model, EMPTY_PLAN_NOTE)
            val lead = DraftAgent(leadEntry.id, leadEntry.name, model, plan.lead.why, lead = true,
                enableShell = library.shellAvailable && leadEntry.shellRecommended)
            var shellTaken = lead.enableShell
            // Only one agent per run may use the shell: the lead if it recommends it, else the first member that does.
            val members = plan.members.mapNotNull { p -> byId[p.id]?.takeIf { it.kind == "local" && it.id != lead.catalogId } }
                .distinctBy { it.id }.map { entry ->
                    val shell = !shellTaken && library.shellAvailable && entry.shellRecommended
                    if (shell) shellTaken = true
                    DraftAgent(entry.id, entry.name, model, plan.members.first { it.id == entry.id }.why, enableShell = shell)
                }
            val team = setOf(lead.catalogId) + members.map { it.catalogId }
            val workers = plan.workers.mapNotNull { p -> byId[p.id]?.takeIf { it.kind == "worker" }
                ?.let { DraftAgent(it.id, it.name, model, p.why, attachTo = p.attachTo?.takeIf(team::contains) ?: lead.catalogId) } }
                .distinctBy { it.catalogId }
            // A lead with nobody to delegate to isn't a team (a cautious planner keeps nothing): use the starter team.
            if (members.isEmpty() && plan.requestedAgentCount != 1) return fallback(library, model, EMPTY_PLAN_NOTE)
            return TeamDraft(listOf(lead) + members + workers)
        }

        fun fallback(library: SwarmLibrary?, model: String, note: String?): TeamDraft {
            val names = library?.agents?.associate { it.id to it.name }.orEmpty()
            return TeamDraft(STARTER.mapIndexed { i, (id, name) -> DraftAgent(id, names[id] ?: name, model, if (i == 0) "starter lead" else "starter team", lead = i == 0) }, note)
        }
    }
}
