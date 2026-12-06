package com.example.openrouteragent.data.swarm

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.openrouteragent.AgentStorage
import com.example.openrouteragent.MINI_APP_MAX_CHARS
import com.example.openrouteragent.MiniApp
import com.example.openrouteragent.miniAppRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.SerializationException
import java.io.IOException

/** The team proposal shown in the launcher. [Failed] still carries a usable starter team. */
internal sealed interface Proposal {
    data object Idle : Proposal
    data object Loading : Proposal
    data class Ready(val draft: TeamDraft, val costUsd: Double = 0.0) : Proposal
    data class Failed(val draft: TeamDraft) : Proposal
}

/**
 * Where the one-time plan review (POST /v1/swarms/proposals) stands. [Planning] is set only while that request is really in
 * flight, so the launcher's busy state is never decorative. A finished proposal is not a state here: it is [SwarmViewModel.draft].
 */
internal sealed interface PlanReview {
    data object Idle : PlanReview
    data object Planning : PlanReview
    /** The server answered 404 or 405: it has no plan review, so the team is built by hand or suggested from the library. */
    data object Unsupported : PlanReview
    data class Failed(val message: String) : PlanReview
}

internal const val CANT_REVIEW_PLANS = "This swarm server can't review plans yet. Open New swarm and use \"Build the team yourself\", or update the server."

/** The text to show for a review state that needs the user's attention; null when there is nothing to say. */
internal val PlanReview.message: String? get() = when (this) {
    PlanReview.Unsupported -> CANT_REVIEW_PLANS
    is PlanReview.Failed -> message
    else -> null
}

/** Maps what went wrong with the proposals request to a state that says so plainly and names the next step. */
internal fun planReviewFailure(e: Exception): PlanReview {
    fun because(x: SwarmHttpException) = x.reason?.trim()?.takeIf { it.isNotEmpty() }?.take(160)?.let { ": $it" }.orEmpty()
    return when {
        e is SwarmHttpException && (e.code == 404 || e.code == 405) -> PlanReview.Unsupported
        e is SwarmHttpException && (e.code == 401 || e.code == 403) -> PlanReview.Failed(
            "The swarm server refused the dev secret (HTTP ${e.code}). Check it in Settings, then try again. Nothing was launched.")
        e is SwarmHttpException && e.code == 400 -> PlanReview.Failed(
            "The server rejected the planning request (HTTP 400${because(e)}). Check your API key and the run settings. Nothing was launched.")
        e is SwarmHttpException -> PlanReview.Failed(
            "Planning failed (HTTP ${e.code}${because(e)}). Nothing was launched. Try again, or build the team yourself.")
        e is SerializationException -> PlanReview.Failed(
            "The server's plan wasn't in the expected format. Nothing was launched. Try again, or build the team yourself.")
        e is IOException -> PlanReview.Failed(
            "Couldn't get a plan from the server (${e.message?.take(120) ?: "connection problem"}). Nothing was launched. Check the connection and try again.")
        e is IllegalArgumentException -> PlanReview.Failed("${e.message ?: "The planning request isn't valid."} Nothing was launched.")
        else -> PlanReview.Failed("Planning failed. Nothing was launched. Try again, or build the team yourself.")
    }
}

/** What the launcher's fields hold; kept in the view model so closing the sheet keeps them. */
internal data class LauncherForm(val title: String? = null, val goal: String = "", val budget: String = "2.00", val turns: String = "40",
    val wait: String = "10", val hiring: Hiring = Hiring.CATALOG,
    /** Null until chosen: the launcher then offers the swarm's default model. Blank means no backup. */
    val backupModel: String? = null,
    /** Null until chosen: the model new and unspecified agents use, offered as the swarm's default model. */
    val agentModel: String? = null,
    /** What the run should hand over: one of [DELIVERABLE_TYPES]. */
    val output: String = DEFAULT_OUTPUT)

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
    /** The team being built by hand (or suggested from the library) when the user skips plan review. */
    private val _team = MutableStateFlow<TeamDraft?>(null)
    val team = _team.asStateFlow()
    /** The plan and team the server proposed, waiting for the user to approve or edit. Null when none is pending. */
    private val _draft = MutableStateFlow<SwarmDraft?>(null)
    val draft = _draft.asStateFlow()
    private val _review = MutableStateFlow<PlanReview>(PlanReview.Idle)
    val review = _review.asStateFlow()
    private val _form = MutableStateFlow(LauncherForm())
    val form = _form.asStateFlow()
    fun setTeam(team: TeamDraft) { _team.value = team }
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

    /**
     * The by-hand path: asks the server's library planner (POST /v1/swarms/plan) for a team. Any failure still yields the
     * starter team, with a one-line reason. This is not the plan review; see [propose].
     */
    fun suggestTeam(goal: String, planner: PlannerChoice, provider: SwarmProvider, model: String, outputType: String) {
        proposing?.cancel()
        _proposal.value = Proposal.Loading
        proposing = viewModelScope.launch {
            try {
                val server = withContext(Dispatchers.IO) { storage.loadSwarmServer() }
                val client = SwarmSession.client(server)
                val library = _library.value ?: client.library().also { _library.value = it }
                val plan = client.plan(PlanRequest(withAndroidMiniAppTarget(goal.trim(), outputType), planner), provider)
                val team = TeamDraft.fromPlan(plan, library, model)
                _team.value = team
                _proposal.value = Proposal.Ready(team, plan.costUsd)
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                val reason = (e.message ?: e.javaClass.simpleName).take(60)
                val team = TeamDraft.fallback(_library.value, model, "Couldn't plan ($reason); using the starter team.")
                _team.value = team
                _proposal.value = Proposal.Failed(team)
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

    /**
     * Step one of plan review: the server rewrites the prompt as a plan and proposes a team. Nothing runs or launches yet,
     * and the request is the only thing that spends credit. [review] is [PlanReview.Planning] exactly while it is in flight;
     * the result is [draft], or a [PlanReview.Failed] / [PlanReview.Unsupported] that the launcher shows with its next step.
     * [providerModels] is the selected provider's model IDs when it isn't OpenRouter: a proposed agent whose model that provider
     * doesn't offer is left on the run's agent model instead.
     */
    fun propose(request: SwarmProposalRequest, provider: SwarmProvider, providerModels: Set<String>? = null) = work {
        _review.value = PlanReview.Planning
        try {
            val server = withContext(Dispatchers.IO) { storage.loadSwarmServer() }
            if (server.baseUrl.isBlank() || server.secret.isBlank()) {
                _review.value = PlanReview.Failed("Connect your swarm server in Settings first. Nothing was launched.")
                return@work
            }
            val proposal = SwarmSession.client(server).propose(request, provider).let { p ->
                if (providerModels == null) p
                else p.copy(agents = p.agents.map { a -> if (a.model.isBlank() || a.model in providerModels) a else a.copy(model = "") })
            }
            if (proposal.improvedPlan.isBlank() && proposal.agents.isEmpty()) {
                _review.value = PlanReview.Failed("The server sent back an empty plan. Nothing was launched. Try again, or build the team yourself.")
                return@work
            }
            _draft.value = SwarmDraft(request, proposal.copy(
                originalPrompt = request.prompt,
                improvedPlan = proposal.improvedPlan.ifBlank { request.prompt }, agents = proposal.agents.withOneLead().withOneShell())
                .withOutput(request.outputType))
            _review.value = PlanReview.Idle
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { _review.value = planReviewFailure(e) }
        finally {
            // Whatever ended the request, the busy state must not outlive it; a failure also reaches the main screen.
            if (_review.value == PlanReview.Planning) _review.value = PlanReview.Idle
            _review.value.message?.let { _notice.value = it }
        }
    }
    /** Keeps the user's edits to the pending review (plan text, team) so closing the sheet doesn't lose them. */
    fun editDraft(draft: SwarmDraft) { _draft.value = draft }
    /** Drops a pending proposal so the user can start over from their own prompt. */
    fun discardDraft() { _draft.value = null }

    /**
     * Starts a run. [approved] is the reviewed draft when the launch comes from plan review; it is kept until the
     * server confirms the run, so the user's edits survive a failed launch.
     */
    fun launch(spec: SwarmLaunch, provider: SwarmProvider, approved: SwarmDraft? = null) = work {
        if (approved != null) _draft.value = approved
        require(state.value.snapshot?.run?.status !in setOf("RUNNING","PAUSED") || SwarmSession.attachedId == null)
        val server = withContext(Dispatchers.IO) { storage.loadSwarmServer() }
        val client = SwarmSession.client(server)
        provider.problem?.let { _notice.value = it; return@work }
        val run = try { client.launch(spec, provider) } catch (e: CancellationException) { throw e }
        catch (e: SwarmHttpException) {
            // A 400 is a validation answer: the server started nothing, so say what it refused (e.g. a deliverable path, an
            // unknown skill or a second shell agent, named by agent).
            _notice.value = if (e.code == 400) "The server didn't accept the launch (${(e.detail?.let { launchRefusal(it, spec) } ?: e.reason ?: e.error ?: "HTTP 400").take(200)}). Nothing was launched."
                else "Launch was not confirmed. Check server runs before retrying to avoid a duplicate paid run."
            return@work
        }
        catch (_: Exception) {
            _notice.value = "Launch was not confirmed. Check server runs before retrying to avoid a duplicate paid run."
            return@work
        }
        SwarmSession.attach(client, server, run.id)
        withContext(Dispatchers.IO) { storage.saveSwarmRunId(run.id) }
        _proposal.value = Proposal.Idle; _team.value = null; _draft.value = null; _review.value = PlanReview.Idle; _form.value = LauncherForm()
    }
    /** The attached run's end result (files to open, share and save). */
    val result = SwarmSession.repository.result
    /** What the result card is fetching right now: [WHOLE_RESULT] for the full download, else a file's path. Null when idle. */
    private val _resultWork = MutableStateFlow<String?>(null)
    val resultWork = _resultWork.asStateFlow()
    /** One line under the result card: what was saved, or why opening, sharing or saving failed. */
    private val _resultNotice = MutableStateFlow<String?>(null)
    val resultNotice = _resultNotice.asStateFlow()
    fun refreshResult() = repository.refreshResult()
    fun resultNotice(text: String?) { _resultNotice.value = text }

    /**
     * Downloads the whole result ([path] null: the one file, or the zip of all of them) or one file of it into the app's share
     * cache, and returns it ready to hand to another app. Null after saying why on the card.
     */
    suspend fun prepareResult(path: String?): SwarmResultCopy? {
        val res = result.value.result ?: return null
        if (_resultWork.value != null) return null
        val file = if (path == null) null else res.files.firstOrNull { it.path == path } ?: return null
        val download = res.download
        val name = file?.path ?: download?.filename ?: return null
        val mime = file?.mime ?: download?.mime ?: "application/octet-stream"
        _resultWork.value = path ?: WHOLE_RESULT
        _resultNotice.value = null
        return try {
            withContext(Dispatchers.IO) {
                val server = storage.loadSwarmServer()
                val target = swarmResultCacheFile(getApplication<Application>(), res.runId, if (path == null) "download" else "files", name)
                    ?: throw IOException("That file name can't be saved on this phone.")
                val client = SwarmSession.client(server)
                if (path == null) client.downloadResult(res.runId, target) else client.downloadResultFile(res.runId, path, target)
                SwarmResultCopy(target, mime, target.name)
            }
        } catch (e: CancellationException) { throw e }
        catch (e: SwarmHttpException) {
            _resultNotice.value = if (e.code == 404) "The server no longer has that file. Pull the result again." else "Couldn't download it (server HTTP ${e.code})."
            null
        } catch (e: Exception) { _resultNotice.value = "Couldn't download it. ${e.message?.take(120) ?: "Check the connection."}"; null }
        finally { _resultWork.value = null }
    }

    /** Mini apps made from results here, by [miniAppKey], so a second tap opens the app instead of installing a copy. */
    private val _resultMiniApps = MutableStateFlow<Map<String, String>>(emptyMap())
    val resultMiniApps = _resultMiniApps.asStateFlow()

    /**
     * Downloads the result as a `.miniapp` and installs it as a mini app (saved with network off, like any import). Returns the
     * app for the screen to open, or null after saying why on the card. Runs once at a time; when this result was already added
     * and the app still exists, returns that app instead of installing it again.
     */
    suspend fun addResultMiniApp(): MiniApp? {
        val res = result.value.result ?: return null
        if (!res.miniApp || _resultWork.value != null) return null
        val key = miniAppKey(res)
        val context = getApplication<Application>()
        _resultWork.value = MINI_APP_RESULT
        _resultNotice.value = null
        return try {
            withContext(Dispatchers.IO) {
                val repo = miniAppRepository(context)
                _resultMiniApps.value[key]?.let(repo::find)?.let { return@withContext it }
                val target = swarmResultCacheFile(context, res.runId, "miniapp", "result.miniapp")
                    ?: throw IOException("Couldn't make room for the mini app on this phone.")
                SwarmSession.client(storage.loadSwarmServer()).downloadResultMiniApp(res.runId, target)
                val bytes = try {
                    require(target.length() <= MINI_APP_MAX_CHARS * 2L) { "The mini app is too large to add." }
                    target.readBytes()
                } finally { target.delete() }
                val app = repo.installImport(repo.inspectImport(bytes, "result.miniapp"))
                // Recorded before anything else can cancel, so a cancelled caller still can't install it twice.
                _resultMiniApps.update { it + (key to app.id) }
                _resultNotice.value = "Added ${app.name} to your mini apps. It runs offline."
                app
            }
        } catch (e: CancellationException) { throw e }
        catch (e: SwarmHttpException) {
            _resultNotice.value = when {
                e.code == 404 && e.error == "not_a_miniapp" -> "The server says this result isn't a mini app."
                e.code == 404 -> "The server no longer has this result. Pull the result again."
                else -> "Couldn't download the mini app (server HTTP ${e.code})."
            }
            null
        } catch (e: IllegalArgumentException) { _resultNotice.value = "Couldn't add the mini app. ${e.message?.take(160) ?: ""}".trim(); null }
        catch (e: Exception) { _resultNotice.value = "Couldn't add the mini app. ${e.message?.take(120) ?: "Check the connection."}"; null }
        finally { _resultWork.value = null }
    }

    /** Saves the whole result to a file the user picked with the system's Save dialog. */
    fun saveResultTo(uri: android.net.Uri) = viewModelScope.launch {
        val copy = prepareResult(null) ?: return@launch
        try {
            withContext(Dispatchers.IO) {
                val out = getApplication<Application>().contentResolver.openOutputStream(uri, "wt") ?: throw IOException("Android couldn't open that file for writing.")
                out.use { o -> copy.file.inputStream().use { it.copyTo(o) } }
            }
            _resultNotice.value = "Saved ${copy.name} to your phone."
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { _resultNotice.value = "Couldn't save ${copy.name}. Try another folder, or use Share." }
    }

    fun replay(index: Int?) = repository.replay(index)
    fun interject(action: SwarmInterject) = work {
        check(state.value.replayIndex == null)
        repository.interject(action)
    }
    fun stop() = work { repository.stop() }
    /** Continues the attached run after it ended, then reloads it from the start so the stream picks up the resumed run. */
    fun continueRun(request: ContinueRequest, provider: SwarmProvider, onDone: () -> Unit) = work {
        val id = state.value.snapshot?.run?.id ?: return@work
        val server = withContext(Dispatchers.IO) { storage.loadSwarmServer() }
        val client = SwarmSession.client(server)
        provider.problem?.let { _notice.value = it; return@work }
        try { client.continueRun(id, request, provider) } catch (e: CancellationException) { throw e } catch (e: SwarmHttpException) {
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
