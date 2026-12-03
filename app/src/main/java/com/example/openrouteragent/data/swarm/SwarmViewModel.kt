package com.example.openrouteragent.data.swarm

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.openrouteragent.AgentStorage
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** The team proposal shown in the launcher. [Failed] still carries a usable starter team. */
internal sealed interface Proposal {
    data object Idle : Proposal
    data object Loading : Proposal
    data class Ready(val draft: TeamDraft, val costUsd: Double = 0.0) : Proposal
    data class Failed(val draft: TeamDraft) : Proposal
}

/** What the launcher's fields hold; kept in the view model so closing the sheet keeps them. */
internal data class LauncherForm(val title: String? = null, val goal: String = "", val budget: String = "2.00", val turns: String = "40",
    val wait: String = "10", val hiring: Hiring = Hiring.CATALOG,
    /** Null until chosen: the launcher then offers the swarm's default model. Blank means no backup. */
    val backupModel: String? = null)

internal class SwarmViewModel(application: Application) : AndroidViewModel(application) {
    private val storage = AgentStorage(application)
    // The connection is app-scoped (SwarmSession), so it keeps running, and notifying, after this screen closes.
    private val repository get() = SwarmSession.repository
    val state = SwarmSession.repository.state
    private val _notice = MutableStateFlow<String?>(null)
    val notice = _notice.asStateFlow()
    private val _busy = MutableStateFlow(false)
    val busy = _busy.asStateFlow()

    /** Whether a swarm server is saved: null until first checked. */
    private val _configured = MutableStateFlow<Boolean?>(null)
    val configured = _configured.asStateFlow()
    private val _library = MutableStateFlow<SwarmLibrary?>(null)
    val library = _library.asStateFlow()
    private val _proposal = MutableStateFlow<Proposal>(Proposal.Idle)
    val proposal = _proposal.asStateFlow()
    private val saved = MutableStateFlow<List<SwarmGoal>>(emptyList())
    val goals: StateFlow<List<SwarmGoal>> = saved.map(::mergeGoals).stateIn(viewModelScope, SharingStarted.Eagerly, BUILTIN_GOALS)
    private var proposing: Job? = null
    private val _draft = MutableStateFlow<TeamDraft?>(null)
    val draft = _draft.asStateFlow()
    private val _form = MutableStateFlow(LauncherForm())
    val form = _form.asStateFlow()
    fun setDraft(draft: TeamDraft) { _draft.value = draft }
    fun setForm(form: LauncherForm) { _form.value = form }

    init {
        viewModelScope.launch {
            saved.value = runCatching { withContext(Dispatchers.IO) { storage.loadSwarmGoals() } }.getOrDefault(emptyList())
        }
    }

    fun resume() {
        if (_busy.value) return
        work {
            val (server,id) = withContext(Dispatchers.IO) { storage.loadSwarmServer() to storage.swarmRunId() }
            _configured.value = server.baseUrl.isNotBlank() && server.secret.isNotBlank()
            if (id != null && server.baseUrl.isNotBlank() && server.secret.isNotBlank()) {
                SwarmSession.attach(SwarmSession.client(server), server, id)
            } else if (SwarmSession.attachedId != null) SwarmSession.detach()
        }
    }

    /** Loads the server's agent library once; a failure leaves it null and the launcher offers a retry. */
    fun loadLibrary() {
        if (_library.value != null) return
        viewModelScope.launch {
            try {
                val server = withContext(Dispatchers.IO) { storage.loadSwarmServer() }
                _library.value = SwarmSession.client(server).library()
            } catch (e: CancellationException) { throw e } catch (_: Exception) { }
        }
    }

    /** Asks the server to propose a team. Any failure still yields the starter team, with a one-line reason. */
    fun propose(goal: String, planner: PlannerChoice, key: String, model: String) {
        proposing?.cancel()
        _proposal.value = Proposal.Loading
        proposing = viewModelScope.launch {
            try {
                val server = withContext(Dispatchers.IO) { storage.loadSwarmServer() }
                val client = SwarmSession.client(server)
                val library = _library.value ?: client.library().also { _library.value = it }
                val plan = client.plan(PlanRequest(goal.trim(), planner), key)
                val draft = TeamDraft.fromPlan(plan, library, model)
                _draft.value = draft
                _proposal.value = Proposal.Ready(draft, plan.costUsd)
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                val reason = (e.message ?: e.javaClass.simpleName).take(60)
                val draft = TeamDraft.fallback(_library.value, model, "Couldn't plan ($reason); using the starter team.")
                _draft.value = draft
                _proposal.value = Proposal.Failed(draft)
            }
        }
    }

    fun clearProposal() { proposing?.cancel(); _proposal.value = Proposal.Idle }

    fun saveGoal(goal: SwarmGoal) = persistGoals(saved.value.filterNot { it.title == goal.title } + goal.copy(builtIn = false))
    fun deleteGoal(title: String) = persistGoals(saved.value.filterNot { it.title == title })
    private fun persistGoals(next: List<SwarmGoal>) {
        saved.value = next
        viewModelScope.launch {
            try { withContext(Dispatchers.IO) { storage.saveSwarmGoals(next) } }
            catch (e: CancellationException) { throw e } catch (_: Exception) { _notice.value = "Couldn't save your goals." }
        }
    }

    fun launch(spec: SwarmLaunch, key: String) = work {
        require(state.value.snapshot?.run?.status !in setOf("RUNNING","PAUSED") || SwarmSession.attachedId == null)
        val server = withContext(Dispatchers.IO) { storage.loadSwarmServer() }
        val client = SwarmSession.client(server)
        val run = try { client.launch(spec, key) } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            _notice.value = "Launch was not confirmed. Check server runs before retrying to avoid a duplicate paid run."
            return@work
        }
        SwarmSession.attach(client, server, run.id)
        withContext(Dispatchers.IO) { storage.saveSwarmRunId(run.id) }
        _proposal.value = Proposal.Idle; _draft.value = null; _form.value = LauncherForm()
    }
    fun replay(index: Int?) = repository.replay(index)
    fun interject(action: SwarmInterject) = work {
        check(state.value.replayIndex == null)
        repository.interject(action)
    }
    fun stop() = work { repository.stop() }
    /** Continues the attached run after it ended, then reloads it from the start so the stream picks up the resumed run. */
    fun continueRun(request: ContinueRequest, key: String, onDone: () -> Unit) = work {
        val id = state.value.snapshot?.run?.id ?: return@work
        val server = withContext(Dispatchers.IO) { storage.loadSwarmServer() }
        val client = SwarmSession.client(server)
        try { client.continueRun(id, request, key) } catch (e: CancellationException) { throw e } catch (e: SwarmHttpException) {
            _notice.value = when (e.error) { "run_not_resumable" -> "This run started before runs could be continued, so it can't be."
                "run_active" -> "The run is already running."
                "nothing_to_continue" -> "Every agent had finished. Add a note telling the lead what to do next."
                "budget_not_above_spent" -> "The budget must be above what the run already spent."
                else -> "Couldn't continue the run (server HTTP ${e.code})." }
            return@work
        }
        SwarmSession.attach(client, server, id, fresh = true)
        onDone()
    }
    private fun work(block: suspend () -> Unit) {
        if (_busy.value) return
        _busy.value = true
        _notice.value = null
        viewModelScope.launch {
            try { block() } catch (e: CancellationException) { throw e }
            catch (_: Exception) { _notice.value = "Swarm request failed. Check server configuration and connection before retrying." }
            finally { _busy.value = false }
        }
    }
}
