package com.example.openrouteragent.ui.swarm

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.openrouteragent.AgentConfig
import com.example.openrouteragent.AgentStorage
import com.example.openrouteragent.DEFAULT_MODEL
import com.example.openrouteragent.data.swarm.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.time.ZoneId

// What the replay viewer knows about a run bundle, and the work behind its actions (summary, save, share).
// Every busy flag here is set only while that work is really in flight, and every failure ends as a notice that names the next step.

/** The viewer's own page, served by WebViewAssetLoader from `cacheDir/replay/view.html`. */
internal const val REPLAY_VIEW_URL = "https://appassets.androidplatform.net/replay/view.html"

internal fun replayStoreDir(context: Context) = File(context.filesDir, "replays")
internal fun replayViewDir(context: Context) = File(context.cacheDir, "replay")
/** FileProvider (res/xml/shared_files.xml) shares only `cacheDir/shared/`. */
internal fun replayShareDir(context: Context) = File(context.cacheDir, "shared/replay")

internal data class SummaryInfo(val model: String, val generatedAt: Long, val uptoEventId: Long)

/** The header facts of a bundle, read once so the screen never has to guess. [lastEventId] is the highest event id the bundle shows. */
internal data class ReplayInfo(val runId: String, val goal: String, val status: String, val reason: String?, val spent: Double,
    val createdAt: Long, val updatedAt: Long, val exportedAt: Long, val inProgress: Boolean, val agents: Int, val lastEventId: Long,
    val summary: SummaryInfo?)

internal enum class SummaryAction(val label: String) {
    GENERATE("Generate summary"), UPDATE("Update summary"), CURRENT("Summary is up to date")
}

/**
 * Generate when there is no summary; update when the run has moved past it. A run that is still going always counts as moved on:
 * the bundle can't show the log's true last id when it ends in token deltas, so "up to date" can't be promised for a live run.
 * A summary that points past the bundle's last id (the log ended in folded token deltas) is current.
 */
internal fun ReplayInfo.summaryAction(): SummaryAction = when {
    summary == null -> SummaryAction.GENERATE
    inProgress || summary.uptoEventId < lastEventId -> SummaryAction.UPDATE
    else -> SummaryAction.CURRENT
}

private const val DAMAGED = "This replay is damaged or isn't a swarm run replay."

/** Throws IllegalArgumentException when [bundleJson] is not a swarm run bundle. */
internal fun parseReplayInfo(bundleJson: String): ReplayInfo {
    val element = try { swarmJson.parseToJsonElement(bundleJson) } catch (e: IllegalArgumentException) { throw IllegalArgumentException(DAMAGED, e) }
    val root = element as? JsonObject ?: throw IllegalArgumentException(DAMAGED)
    if (root.str("format") != "swarm-run-bundle") throw IllegalArgumentException(DAMAGED)
    val run = root["run"] as? JsonObject ?: throw IllegalArgumentException(DAMAGED)
    return ReplayInfo(
        runId = run.str("id").orEmpty(), goal = run.str("goal").orEmpty(), status = run.str("status") ?: "UNKNOWN", reason = run.str("reason"),
        spent = run.num("spent") ?: 0.0, createdAt = run.long("createdAt") ?: 0, updatedAt = run.long("updatedAt") ?: 0,
        exportedAt = root.long("exportedAt") ?: 0, inProgress = (root["inProgress"] as? JsonPrimitive)?.booleanOrNull == true,
        agents = (root["nodes"] as? JsonArray)?.count { (it as? JsonObject)?.str("kind") == "LOCAL_AGENT" } ?: 0,
        lastEventId = (root["events"] as? JsonArray)?.maxOfOrNull { (it as? JsonObject)?.long("id") ?: 0L } ?: 0L,
        summary = (root["summary"] as? JsonObject)?.let { SummaryInfo(it.str("model").orEmpty(), it.long("generatedAt") ?: 0, it.long("uptoEventId") ?: 0) })
}

/** The time a replay stands for: when its bundle was cut (a live run is "as of" then), else the run's last update. */
internal fun ReplayInfo.asOf(): Long = exportedAt.takeIf { it > 0 } ?: updatedAt

/** A price that can't round away to nothing: a charge under a tenth of a cent says so instead of showing $0.000. */
internal fun costLabel(value: Double): String = if (value > 0 && value < 0.0005) "<$0.001" else usd(value)

private fun summaryReason(reason: String?): String {
    val http = Regex("""upstream_http_(\d+)""").matchEntire(reason.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
    return when {
        http == 429 -> "The model provider rate-limited the request and retries ran out."
        http != null && http >= 500 -> "The model provider kept failing (HTTP $http) and retries ran out."
        http != null -> "The model provider refused the request (HTTP $http)."
        reason == "upstream_connection_failed" -> "The server couldn't reach the model provider."
        reason?.startsWith("upstream_") == true -> "The model provider's reply broke off (${reason.removePrefix("upstream_").replace('_', ' ')})."
        reason == "summary_invalid_json" -> "The model's reply couldn't be used, so no summary was kept."
        else -> "The server couldn't write the summary."
    }
}

/**
 * Why a summary failed and what it cost. A failure the server reports with `costUsd` shows that cost; one it reports without means the
 * server billed nothing. A timeout, a dropped connection or a leave says the cost is unknown: the server may still have billed the call.
 */
internal fun summaryFailureText(e: Throwable): String = when {
    e is SwarmHttpException && e.error == "summary_failed" ->
        "Summary failed: ${summaryReason(e.reason)} " + (e.costUsd?.let { "Cost: ${costLabel(it)}." } ?: "No charge was reported.")
    e is SwarmHttpException && e.code == 404 -> "The swarm server no longer has this run, so it can't be summarised. Nothing was written."
    e is SwarmHttpException && e.code == 400 && e.error == "missing_or_invalid_openrouter_key" ->
        "The server says the OpenRouter key is missing or invalid. Check it in Settings. Nothing was written."
    e is SwarmHttpException && e.code == 400 && e.error == "missing_or_invalid_provider_key" ->
        "The server says the selected provider's API key is missing or invalid. Check it in Settings. Nothing was written."
    e is SwarmHttpException && e.code == 400 && e.error == "invalid_provider_base_url" ->
        "The server can't use the selected provider's base URL (it must be a public https address). Check it in Settings. Nothing was written."
    e is SwarmHttpException && e.code == 400 -> "The server rejected the summary request (HTTP 400). Nothing was written."
    e is SwarmHttpException && (e.code == 401 || e.code == 403) ->
        "The swarm server refused the dev secret (HTTP ${e.code}). Check it in Swarm settings. Nothing was written."
    e is SwarmHttpException -> "The server answered with an error (HTTP ${e.code}). It may still have written the summary, so the cost is unknown." +
        (e.costUsd?.let { " It reported a cost of ${costLabel(it)}." } ?: "")
    e is IOException -> "Didn't hear back from the server (${e.message?.take(100) ?: "connection problem"}). It may still write the summary and charge " +
        "your API key, so the cost is unknown. Check the run before asking again."
    e is IllegalArgumentException -> "${e.message ?: "The summary request isn't valid."} Nothing was sent."
    else -> "The summary didn't finish and the cost is unknown. Check the run before asking again."
}

/** Why a replay could not be opened, with the next step. */
internal fun loadFailureText(e: Throwable, source: RunSource): String = when {
    e is ReplayMissing -> "This saved replay is no longer on this phone."
    e is SetupProblem -> e.message.orEmpty()
    e is SwarmHttpException && e.code == 404 -> "The swarm server no longer has this run. If you saved it on this phone, open it from Saved on phone."
    e is SwarmHttpException && (e.code == 401 || e.code == 403) ->
        "The swarm server refused the dev secret (HTTP ${e.code}). Check it in Swarm settings, then retry."
    e is SwarmHttpException -> "The swarm server couldn't send the replay (HTTP ${e.code}). Retry in a moment."
    e is IllegalStateException -> e.message ?: "The replay player built into this app couldn't be prepared."
    e is IllegalArgumentException -> e.message ?: DAMAGED
    e is IOException && source is RunSource.Server -> "Couldn't reach the swarm server (${e.message?.take(100) ?: "connection problem"}). Check the connection, then retry."
    e is IOException -> "Couldn't read the saved replay (${e.message?.take(100) ?: "disk problem"})."
    else -> "The replay couldn't be opened. Retry."
}

private class ReplayMissing : IOException("The saved replay is missing.")
private class SetupProblem(message: String) : IOException(message)

internal sealed interface ReplayLoad {
    data class Loading(val text: String) : ReplayLoad
    data class Failed(val message: String, val retryable: Boolean = true) : ReplayLoad
    /** [viewUrl] changes whenever the page is rewritten, so the viewer loads the new file and not a cached one. */
    data class Ready(val info: ReplayInfo, val fileName: String, val viewUrl: String) : ReplayLoad
}

/** What is really in flight. A busy label on screen exists only while its entry is here. */
internal enum class ReplayWork { SUMMARY, REFRESH, SAVE_OFFLINE, SAVE_FILE, SHARE }

internal enum class ReplayNoticeKind { SUMMARY, EXPORT, VIEWER }
internal data class ReplayNotice(val kind: ReplayNoticeKind, val text: String, val error: Boolean = false, val canRetry: Boolean = false)

/** A file in the shared cache folder and the FileProvider address another app can read it from. */
internal class ShareFile(val uri: Uri, val fileName: String)

private class Page(val bundle: String, val html: String, val info: ReplayInfo, val fileName: String)

internal class ReplayViewModel(application: Application) : AndroidViewModel(application) {
    private val app: Application get() = getApplication()
    /** Seams for tests: the zone the file name is stamped in, and how a chosen document is opened for writing. */
    internal var zone: ZoneId = ZoneId.systemDefault()
    internal var openOutput: (Uri) -> OutputStream? = { app.contentResolver.openOutputStream(it, "wt") }

    private val _load = MutableStateFlow<ReplayLoad>(ReplayLoad.Loading("Opening the replay…"))
    val load: StateFlow<ReplayLoad> = _load.asStateFlow()
    private val _work = MutableStateFlow<Set<ReplayWork>>(emptySet())
    val work: StateFlow<Set<ReplayWork>> = _work.asStateFlow()
    private val _notices = MutableStateFlow<List<ReplayNotice>>(emptyList())
    val notices: StateFlow<List<ReplayNotice>> = _notices.asStateFlow()

    private var source: RunSource? = null
    private var page: Page? = null
    private var published = 0
    private var generation = 0

    /** Opens [source] once; asking again for the same run (a rotation) changes nothing. */
    fun start(source: RunSource) {
        if (this.source == source) return
        this.source = source
        open()
    }

    /** Reads the replay again from where it came from. */
    fun reload() = open()

    /** Retry on the screen: re-shows a replay we already hold (the view stopped), else reads it again. */
    fun retry() {
        val held = page
        if (held != null && _load.value is ReplayLoad.Failed) publish(held) else open()
    }

    fun dismiss(kind: ReplayNoticeKind) = setNotice(kind, null)
    fun report(kind: ReplayNoticeKind, text: String, error: Boolean = true) = setNotice(kind, ReplayNotice(kind, text, error))

    /** The web view's renderer died (usually memory on a very long run): the page is still here, so Retry only shows it again. */
    fun rendererGone() {
        if (page != null) _load.value = ReplayLoad.Failed("The replay view stopped (the phone may have run out of memory). Retry to open it again.")
    }

    private fun setNotice(kind: ReplayNoticeKind, notice: ReplayNotice?) =
        _notices.update { list -> list.filterNot { it.kind == kind } + listOfNotNull(notice) }
    private fun working(item: ReplayWork, on: Boolean) = _work.update { if (on) it + item else it - item }

    private fun open() {
        val src = source ?: return
        val mine = ++generation
        val showing = _load.value is ReplayLoad.Ready
        if (showing) working(ReplayWork.REFRESH, true)
        else _load.value = ReplayLoad.Loading(if (src is RunSource.Server) "Getting the replay from the server…" else "Opening the saved replay…")
        viewModelScope.launch {
            try {
                val built = buildPage(src)
                if (mine == generation) publish(built)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (mine != generation) return@launch
                val text = loadFailureText(e, src)
                if (showing) setNotice(ReplayNoticeKind.VIEWER, ReplayNotice(ReplayNoticeKind.VIEWER, "Couldn't refresh the replay: $text", error = true, canRetry = true))
                else _load.value = ReplayLoad.Failed(text, retryable = e !is ReplayMissing)
            } finally { if (mine == generation) working(ReplayWork.REFRESH, false) }
        }
    }

    private fun publish(p: Page) {
        page = p
        val url = if (published == 0) REPLAY_VIEW_URL else "$REPLAY_VIEW_URL?r=$published"
        published++
        setNotice(ReplayNoticeKind.VIEWER, null)
        _load.value = ReplayLoad.Ready(p.info, p.fileName, url)
    }

    /** The server (with its client) and the storage that holds the user's key. Throws [SetupProblem] with words for the user. */
    private suspend fun serverAndStorage(): Pair<SwarmApiClient, AgentStorage> = withContext(Dispatchers.IO) {
        val storage = SwarmSession.storageFactory(app)
        val server = try { storage.loadSwarmServer() }
            catch (e: IOException) { throw SetupProblem("Android couldn't read the saved swarm server settings. Open Swarm settings and enter them again.") }
        if (server.baseUrl.isBlank() || server.secret.isBlank()) throw SetupProblem("Connect your swarm server in Swarm settings first.")
        val client = try { SwarmSession.client(server) }
            catch (e: IllegalArgumentException) { throw SetupProblem("The swarm server settings aren't valid. Use an HTTPS address and the dev secret in Swarm settings.") }
        client to storage
    }

    private suspend fun buildPage(src: RunSource): Page {
        val bundle = when (src) {
            is RunSource.Server -> serverAndStorage().first.bundleJson(src.id)
            is RunSource.Saved -> withContext(Dispatchers.IO) { ReplayStore(replayStoreDir(app)).load(src.id) } ?: throw ReplayMissing()
        }
        val built = withContext(Dispatchers.Default) {
            val info = parseReplayInfo(bundle)
            val player = app.assets.open("replay/player.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
            val html = try { ReplayExport.html(player, bundle) }
                catch (e: IllegalArgumentException) { throw IllegalStateException("The replay player built into this app is damaged. Reinstall the app.", e) }
            val at = info.asOf().takeIf { it > 0 } ?: System.currentTimeMillis()
            Page(bundle, html, info, ReplayExport.fileName(info.goal, at, zone))
        }
        withContext(Dispatchers.IO) {
            val dir = replayViewDir(app).also { it.mkdirs() }
            File(dir, "view.html").writeBytes(built.html.toByteArray(Charsets.UTF_8))
        }
        return built
    }

    /**
     * Asks the server for an AI summary of this run: only on tap, with the app's selected model and its provider's key (OpenRouter's,
     * or the other provider's API base and key when another provider's model is selected). The result
     * (or the failure) names its cost, then the replay is read again so the player shows the new summary.
     */
    fun summarize() {
        val src = source as? RunSource.Server ?: return
        if (_load.value !is ReplayLoad.Ready || ReplayWork.SUMMARY in _work.value) return
        setNotice(ReplayNoticeKind.SUMMARY, null)
        working(ReplayWork.SUMMARY, true)
        viewModelScope.launch {
            var reply: String? = null
            var model = ""
            try {
                val (client, storage) = serverAndStorage()
                val config = try { withContext(Dispatchers.IO) { storage.loadConfig() } }
                    catch (e: IOException) { throw SetupProblem("Android couldn't read the saved API keys. Open Settings and enter them again.") }
                val provider = SwarmProvider.forConfig(config)
                provider.problem?.let { throw SetupProblem(it) }
                // The model as the selected provider knows it, never the app's own "custom/…" or "openai-direct/…" ID.
                model = provider.wireModel(config.model.ifBlank { DEFAULT_MODEL })
                    ?: throw SetupProblem("Choose a ${provider.name} model in Models first.")
                reply = client.summarize(src.id, model, provider)
            } catch (e: CancellationException) { throw e }
            catch (e: SetupProblem) { report(ReplayNoticeKind.SUMMARY, "${e.message} Nothing was sent.") }
            catch (e: Exception) { report(ReplayNoticeKind.SUMMARY, summaryFailureText(e)) }
            finally { working(ReplayWork.SUMMARY, false) }
            reply?.let { afterSummary(src, it, model) }
        }
    }

    private suspend fun afterSummary(src: RunSource.Server, reply: String, askedModel: String) {
        val parsed = runCatching { swarmJson.parseToJsonElement(reply).jsonObject }.getOrNull()
        val cost = parsed?.get("costUsd")?.let { (it as? JsonPrimitive)?.doubleOrNull }?.takeIf { it.isFinite() && it >= 0 }
        val model = parsed?.str("model")?.takeIf { it.isNotBlank() } ?: askedModel
        val spent = if (cost != null) "Cost: ${costLabel(cost)}" else "The server didn't report a cost"
        val ready = "Summary ready · $model · $spent"
        setNotice(ReplayNoticeKind.SUMMARY, ReplayNotice(ReplayNoticeKind.SUMMARY, ready))
        val mine = ++generation
        working(ReplayWork.REFRESH, true)
        try {
            val built = buildPage(src)
            if (mine == generation) publish(built)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (mine == generation) setNotice(ReplayNoticeKind.SUMMARY, ReplayNotice(ReplayNoticeKind.SUMMARY,
                "$ready. The summary is saved on the server, but the replay couldn't be refreshed: ${loadFailureText(e, src)}", error = true, canRetry = true))
        } finally { if (mine == generation) working(ReplayWork.REFRESH, false) }
    }

    /** Keeps this run on the phone exactly as the server sent it. A run still going stays "unfinished, as of" the time it was read. */
    fun saveOffline() {
        val held = page ?: return
        val src = source as? RunSource.Server ?: return
        if (ReplayWork.SAVE_OFFLINE in _work.value) return
        working(ReplayWork.SAVE_OFFLINE, true)
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val i = held.info
                    ReplayStore(replayStoreDir(app)).save(src.id, held.bundle,
                        RunListItem(src.id, i.goal, i.status, i.reason, i.spent, i.createdAt, i.updatedAt, i.agents))
                }
                val i = held.info
                report(ReplayNoticeKind.EXPORT, if (i.inProgress)
                    "Saved on this phone as of ${formatRunTime(i.asOf(), zone)}. The run was still going, so this copy stays unfinished."
                    else "Saved on this phone. Find it under Runs, Saved on phone.", error = false)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { report(ReplayNoticeKind.EXPORT, "Couldn't save on this phone (${e.message?.take(100) ?: "disk problem"}). Nothing was saved. Try Save offline again.") }
            finally { working(ReplayWork.SAVE_OFFLINE, false) }
        }
    }

    /** Writes the whole replay file to a document the user chose (Save to phone). */
    fun writeTo(uri: Uri) {
        val held = page ?: return
        if (ReplayWork.SAVE_FILE in _work.value) return
        working(ReplayWork.SAVE_FILE, true)
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val out = openOutput(uri) ?: throw IOException("Android couldn't open that file for writing.")
                    out.use { it.write(held.html.toByteArray(Charsets.UTF_8)) }
                }
                report(ReplayNoticeKind.EXPORT, "Saved the replay file to your phone. It opens offline in any current browser.", error = false)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                report(ReplayNoticeKind.EXPORT, "Save to phone didn't work (${e.message?.take(100) ?: "disk problem"}). The file may be incomplete, so don't rely on it. Try again, or use Share.")
            } finally { working(ReplayWork.SAVE_FILE, false) }
        }
    }

    /** Writes the replay under `cacheDir/shared/replay/<file name>` and returns the FileProvider address; null (with a notice) if it can't. */
    suspend fun prepareShare(): ShareFile? {
        val held = page ?: return null
        if (ReplayWork.SHARE in _work.value) return null
        working(ReplayWork.SHARE, true)
        return try {
            withContext(Dispatchers.IO) {
                val dir = replayShareDir(app).also { it.mkdirs() }
                // Other apps may still be reading a file shared a moment ago, so only files from earlier days go.
                val cutoff = System.currentTimeMillis() - 24L * 3600 * 1000
                dir.listFiles { f -> f.isFile && f.name.endsWith(".html") && f.lastModified() < cutoff }?.forEach { it.delete() }
                val file = File(dir, held.fileName)
                file.writeBytes(held.html.toByteArray(Charsets.UTF_8))
                ShareFile(FileProvider.getUriForFile(app, app.packageName + ".files", file), held.fileName)
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            report(ReplayNoticeKind.EXPORT, "Couldn't prepare the file to share (${e.message?.take(100) ?: "disk problem"}). Try Share again, or use Save to phone.")
            null
        } finally { working(ReplayWork.SHARE, false) }
    }
}
