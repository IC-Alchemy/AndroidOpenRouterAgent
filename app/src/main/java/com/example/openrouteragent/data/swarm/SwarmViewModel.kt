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
