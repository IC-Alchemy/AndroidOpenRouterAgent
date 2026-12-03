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

internal class SwarmViewModel(application: Application) : AndroidViewModel(application) {
    private val storage = AgentStorage(application)
    private val repository = SwarmRepository(viewModelScope)
    val state = repository.state
    private val _notice = MutableStateFlow<String?>(null)
    val notice = _notice.asStateFlow()
    private val _busy = MutableStateFlow(false)
    val busy = _busy.asStateFlow()
    private var attachedId: String? = null
    private var attachedServer: SwarmServer? = null

    private val _library = MutableStateFlow<SwarmLibrary?>(null)
    val library = _library.asStateFlow()
    private val _proposal = MutableStateFlow<Proposal>(Proposal.Idle)
    val proposal = _proposal.asStateFlow()
    private val saved = MutableStateFlow<List<SwarmGoal>>(emptyList())
    val goals: StateFlow<List<SwarmGoal>> = saved.map(::mergeGoals).stateIn(viewModelScope, SharingStarted.Eagerly, BUILTIN_GOALS)
    private var proposing: Job? = null

    init {
        viewModelScope.launch {
            saved.value = runCatching { withContext(Dispatchers.IO) { storage.loadSwarmGoals() } }.getOrDefault(emptyList())
        }
    }

    fun resume() {
        if (_busy.value) return
        work {
            val (server,id) = withContext(Dispatchers.IO) { storage.loadSwarmServer() to storage.swarmRunId() }
            if (id != null && server.baseUrl.isNotBlank() && server.secret.isNotBlank()) {
                val preserve = attachedId == id && attachedServer == server
                repository.attach(SwarmApiClient(server), id, preserve)
                attachedId = id; attachedServer = server
            } else if (attachedId != null) {
                repository.disconnect(); attachedId = null; attachedServer = null
            }
        }
    }

    /** Loads the server's agent library once; a failure leaves it null and the launcher offers a retry. */
    fun loadLibrary() {
        if (_library.value != null) return
        viewModelScope.launch {
            try {
                val server = withContext(Dispatchers.IO) { storage.loadSwarmServer() }
                _library.value = SwarmApiClient(server).library()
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
                val client = SwarmApiClient(server)
                val library = _library.value ?: client.library().also { _library.value = it }
                val plan = client.plan(PlanRequest(goal.trim(), planner), key)
                _proposal.value = Proposal.Ready(TeamDraft.fromPlan(plan, library, model), plan.costUsd)
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                val reason = (e.message ?: e.javaClass.simpleName).take(60)
                _proposal.value = Proposal.Failed(TeamDraft.fallback(_library.value, model, "Couldn't plan ($reason); using the starter team."))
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
        require(state.value.snapshot?.run?.status !in setOf("RUNNING","PAUSED") || attachedId == null)
        val server = withContext(Dispatchers.IO) { storage.loadSwarmServer() }
        val client = SwarmApiClient(server)
        val run = try { client.launch(spec, key) } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            _notice.value = "Launch was not confirmed. Check server runs before retrying to avoid a duplicate paid run."
            return@work
        }
        attachedId = run.id; attachedServer = server
        repository.attach(client, run.id)
        withContext(Dispatchers.IO) { storage.saveSwarmRunId(run.id) }
        _proposal.value = Proposal.Idle
    }
    fun replay(index: Int?) = repository.replay(index)
    fun interject(action: SwarmInterject) = work {
        check(state.value.replayIndex == null)
        repository.interject(action)
    }
    fun stop() = work { repository.stop() }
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
