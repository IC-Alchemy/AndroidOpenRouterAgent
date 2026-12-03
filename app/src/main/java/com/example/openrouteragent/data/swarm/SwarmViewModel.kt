package com.example.openrouteragent.data.swarm

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.openrouteragent.AgentStorage
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal class SwarmViewModel(application: Application) : AndroidViewModel(application) {
    private val storage = AgentStorage(application)
    private val repository = SwarmRepository(viewModelScope)
    val state = repository.state
    private val _notice = MutableStateFlow<String?>(null)
    val notice = _notice.asStateFlow()
    private val _busy = MutableStateFlow(false)
    val busy = _busy.asStateFlow()
    /** The plan and team the server proposed, waiting for the user to approve or edit. Null when none is pending. */
    private val _draft = MutableStateFlow<SwarmDraft?>(null)
    val draft = _draft.asStateFlow()
    private var attachedId: String? = null
    private var attachedServer: SwarmServer? = null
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
    /** Step one of plan review: get an improved plan and a proposed team back. Nothing runs or launches yet. */
    fun propose(request: SwarmProposalRequest, key: String) = work {
        val server = withContext(Dispatchers.IO) { storage.loadSwarmServer() }
        val proposal = try { SwarmApiClient(server).propose(request, key) } catch (e: CancellationException) { throw e }
        catch (e: SwarmHttpException) {
            _notice.value = if (e.code == 404 || e.code == 405) "This swarm server can't review plans yet. Use Launch fixed team instead."
                else "Planning failed (HTTP ${e.code}). Nothing was launched."
            return@work
        }
        if (proposal.improvedPlan.isBlank() && proposal.agents.isEmpty()) {
            _notice.value = "The server sent back an empty plan. Nothing was launched."
            return@work
        }
        _draft.value = SwarmDraft(request, proposal.copy(
            originalPrompt = proposal.originalPrompt.ifBlank { request.prompt },
            improvedPlan = proposal.improvedPlan.ifBlank { request.prompt }))
    }
    /** Drops a pending proposal so the user can start over from their own prompt. */
    fun discardDraft() { _draft.value = null }
    /**
     * Starts a run. [approved] is the reviewed draft when the launch comes from plan review; it is kept until the
     * server confirms the run, so the user's edits survive a failed launch.
     */
    fun launch(spec: SwarmLaunch, key: String, approved: SwarmDraft? = null) = work {
        if (approved != null) _draft.value = approved
        require(state.value.snapshot?.run?.status !in setOf("RUNNING","PAUSED") || attachedId == null)
        val server = withContext(Dispatchers.IO) { storage.loadSwarmServer() }
        val client = SwarmApiClient(server)
        val run = try { client.launch(spec, key) } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            _notice.value = "Launch was not confirmed. Check server runs before retrying to avoid a duplicate paid run."
            return@work
        }
        attachedId = run.id; attachedServer = server
        if (approved != null) _draft.value = null
        repository.attach(client, run.id)
        withContext(Dispatchers.IO) { storage.saveSwarmRunId(run.id) }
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
