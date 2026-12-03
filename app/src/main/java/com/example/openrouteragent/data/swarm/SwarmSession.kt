package com.example.openrouteragent.data.swarm

import android.content.Context
import com.example.openrouteragent.AgentStorage
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest

/** [ALREADY_ANSWERED]: the server already has an answer (a double tap); [TIMED_OUT]: no reply in time, it may still land. */
internal enum class AnswerResult { SENT, ALREADY_ANSWERED, RUN_FINISHED, NOT_CONFIGURED, FAILED, TIMED_OUT }

internal data class QuestionChanges(val post: List<HumanInput>, val update: List<HumanInput>, val clear: List<String>)

/** By requestId: new questions are posted, ones that just expired are updated, ones that went away are cleared. */
internal fun questionChanges(before: List<HumanInput>, after: List<HumanInput>): QuestionChanges {
    val old = before.associateBy { it.requestId }
    val now = after.associateBy { it.requestId }
    return QuestionChanges(
        post = after.filter { it.requestId !in old },
        update = after.filter { q -> old[q.requestId]?.let { it.expired != q.expired } == true },
        clear = before.mapNotNull { it.requestId }.filter { it !in now },
    )
}

/**
 * The app-wide swarm connection. It outlives the swarm screen, so questions still reach the phone while the app is in
 * the background: [watch] keeps a foreground service up while a run is live and mirrors pending questions into
 * notifications. The view model attaches runs here instead of owning its own repository.
 */
internal object SwarmSession {
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    var repository = SwarmRepository(scope); private set
    private var watcher: Job? = null
    private var shownPending: List<HumanInput> = emptyList()
    private var serviceOn = false
    private var lastOngoing: String? = null
    private var cleanedRun: String? = null
    @Volatile private var attachedClient: SwarmApiClient? = null
    @Volatile var attachedId: String? = null; private set
    @Volatile var attachedServer: SwarmServer? = null; private set

    // Seams for tests: Robolectric has no Android keystore, and MockWebServer speaks plain HTTP.
    internal var storageFactory: (Context) -> AgentStorage = { AgentStorage(it) }
    internal var clientFactory: (SwarmServer) -> SwarmApiClient = { SwarmApiClient(it) }

    fun client(server: SwarmServer) = clientFactory(server)

    /** [fresh] reloads the snapshot and history, e.g. after the run was continued and its old state is stale. */
    fun attach(client: SwarmApiClient, server: SwarmServer, id: String, fresh: Boolean = false) {
        val preserve = !fresh && attachedId == id && attachedServer == server
        attachedClient = client; attachedId = id; attachedServer = server
        repository.attach(client, id, preserve)
    }

    fun detach() {
        attachedClient = null; attachedId = null; attachedServer = null
        repository.disconnect()
    }

    /** Idempotent: starts mirroring the session into the service and notifications. */
    fun watch(context: Context) {
        if (watcher?.isActive == true) return
        val app = context.applicationContext
        watcher = scope.launch { repository.state.collectLatest { render(app, it) } }
    }

    /** One state → service and notifications. Public for tests; [watch] calls it on every change. */
    fun render(context: Context, state: SwarmUiState) {
        val snapshot = state.snapshot
        val live = snapshot != null && snapshot.run.status in setOf("RUNNING", "PAUSED")
        val pending = if (live) snapshot!!.pending else emptyList()
        val names = snapshot?.nodes?.associate { it.id to it.name }.orEmpty()
        val changes = questionChanges(shownPending, pending)
        changes.clear.forEach { SwarmNotifications.clearQuestion(context, it) }
        (changes.post + changes.update).forEach { SwarmNotifications.postQuestion(context, it, names[it.nodeId] ?: "An agent") }
        shownPending = pending
        if (live) {
            val run = snapshot!!.run
            val notice = SwarmNotifications.Ongoing(if (run.status == "PAUSED") "Swarm paused" else "Swarm running",
                SwarmNotifications.ongoingText(run.spent, run.maxBudget, pending.size))
            SwarmNotifications.current = notice
            if (!serviceOn) { serviceOn = true; SwarmRunService.start(context) }
            if (notice.toString() != lastOngoing) { lastOngoing = notice.toString(); SwarmNotifications.showOngoing(context, notice) }
        } else {
            if (serviceOn) { serviceOn = false; SwarmRunService.stop(context) }
            // Also after a restart: a finished run seen for the first time clears questions left by the old process.
            val finishedRun = snapshot?.run?.id?.takeIf { snapshot.run.status !in setOf("RUNNING", "PAUSED") }
            if (lastOngoing != null || (finishedRun != null && finishedRun != cleanedRun)) SwarmNotifications.clearAll(context)
            if (finishedRun != null) cleanedRun = finishedRun
            lastOngoing = null
        }
    }

    /** Sends an answer from anywhere, including a notification after the process was restarted. */
    suspend fun answer(context: Context, nodeId: String, requestId: String, text: String): AnswerResult {
        if (text.isBlank()) return AnswerResult.FAILED
        val (client, runId) = attachedClient?.let { c -> attachedId?.let { c to it } } ?: run {
            val storage = storageFactory(context.applicationContext)
            val (server, id) = try {
                withContext(Dispatchers.IO) { storage.loadSwarmServer() to storage.swarmRunId() }
            } catch (e: CancellationException) { throw e } catch (_: Exception) { return AnswerResult.NOT_CONFIGURED }
            if (id == null || server.baseUrl.isBlank() || server.secret.isBlank()) return AnswerResult.NOT_CONFIGURED
            val built = try { clientFactory(server) } catch (_: Exception) { return AnswerResult.NOT_CONFIGURED }
            built to id
        }
        return try {
            client.interject(runId, SwarmInterject("ANSWER_HUMAN_INPUT", nodeId, text.trim(), requestId))
            AnswerResult.SENT
        } catch (e: CancellationException) { throw e }
        catch (e: SwarmHttpException) { when {
            e.code == 409 && e.error == "invalid_node_or_state" -> AnswerResult.ALREADY_ANSWERED
            e.code == 409 -> AnswerResult.RUN_FINISHED
            else -> AnswerResult.FAILED } }
        catch (_: Exception) { AnswerResult.FAILED }
    }

    internal fun resetForTests() {
        watcher?.cancel(); watcher = null
        scope.cancel()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        repository = SwarmRepository(scope)
        shownPending = emptyList(); serviceOn = false; lastOngoing = null; cleanedRun = null
        attachedClient = null; attachedId = null; attachedServer = null
        storageFactory = { AgentStorage(it) }; clientFactory = { SwarmApiClient(it) }
    }
}
