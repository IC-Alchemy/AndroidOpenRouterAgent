package com.example.openrouteragent

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.view.ViewGroup
import android.widget.FrameLayout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

private const val ORIGIN = "https://agent-runtime.invalid"
private const val ENTRY_URL = "$ORIGIN/index.html"
private const val MAX_HISTORY_BYTES = 6_000_000
private const val WATCHDOG_TICK_MILLIS = 15_000L

data class ToolApproval(
    val decision: String, val name: String, val arguments: String, val url: String, val asksUser: Boolean = false,
    val savesSettings: Boolean = false,
) {
    /** A plain tool call (not a question for the user or a settings change) can be allowed for the rest of the run. */
    val canAllowForRun: Boolean get() = !asksUser && !savesSettings && name != "calendar"
}
data class SdkRunResult(val result: AgentRunResult, val history: String?, val state: String? = null)

internal open class AgentSdkRuntime(private val context: Context) {
    private data class ActiveRun(
        val id: String,
        val completion: CompletableDeferred<SdkRunResult>,
        /** The credential for the selected model's native HTTP requests. */
        val apiKey: String,
        val target: AgentTarget,
        val model: String,
        val idleSeconds: Long,
        val onUpdate: (List<RunUpdate>) -> Unit,
        val onApproval: (ToolApproval) -> Unit,
        val actions: CoroutineScope,
        val onAppAction: (suspend (String, JSONObject) -> JSONObject)?,
        val miniApps: MiniAppTools?,
        val localScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        /** Set when the decision tool is on: the default model and the photos and recordings sent with the prompt. */
        val decisions: DecisionToolRun? = null,
        /** The OpenRouter key, for OpenRouter features such as the decision tool. Blank when none is saved. */
        val openRouterKey: String = apiKey,
        /** Set on OpenAI (direct) runs: OpenAI's hosted tools to add to each request. */
        val openAi: OpenAiHostedTools? = null,
        /** Receives the runtime's checkpoints, so a failed or stopped run can keep and continue its work. */
        val onCheckpoint: (RunCheckpoint) -> Unit = {},
        /** Hosts of the webhook tools that are on for this run. Native webhook calls to any other host are refused. */
        val webhookHosts: Set<String> = emptySet(),
        val modelWindows: Map<String, Int> = emptyMap(),
        val configuredOutput: Int? = null,
        val visionModels: Set<String> = emptySet(),
    ) {
        /** When the runtime or the network last showed the run was alive. Read and written on the main thread. */
        var lastActivity: Long = SystemClock.elapsedRealtime()
        /** Approvals, questions and app actions still open. The idle limit doesn't count while any are. */
        var waitingForUser: Int = 0
        val preparingHttp = mutableMapOf<String, Job>()

        var cumulativeUsage: TokenUsage? = null
        var lastResponseUsage: TokenUsage? = null
        var contextSnapshot: ContextSnapshot? = null
        var lastMeasured: ContextSnapshot? = null
        var measuredModel: String? = null
        var measuredEstimate: Int? = null
        var warnedContext = false
        val toolOutputBudget = ToolOutputBudget()
        val toolBudgetMutex = Mutex()
        fun alive() { lastActivity = SystemClock.elapsedRealtime() }
    }

    private data class DecisionToolRun(
        val model: String,
        val chatId: String,
        val media: List<ChatMedia>,
        /** The chat's Max cost, so a decision isn't asked once the run has spent it. Null for no limit. */
        val maxCost: Double? = null,
    ) {
        /** What this run's decisions have cost so far. Read and written on the main thread. */
        var spent: Double = 0.0
        /** The run's own cost from its latest usage update. Read and written on the main thread. */
        var runCost: Double = 0.0
    }

    private val main = Handler(Looper.getMainLooper())
    private val transport = AgentHttpTransport()
    private val imageStore = ChatImageStore(context.applicationContext)
    private val nativeWebhook = NativeWebhook()
    private val webhookAudit = WebhookAuditLog(File(context.applicationContext.filesDir, "webhook-audit.jsonl"))
    private var host: FrameLayout? = null
    private var view: WebView? = null
    private var ready = CompletableDeferred<Unit>()
    private var activeRun: ActiveRun? = null

    // Request interception runs on WebView worker threads.
    @Volatile private var approvedToolOrigins: Set<Triple<String, String, Int>> = emptySet()
    // The run and chat whose media the runtime may read and save. Read on the JavaScript bridge thread.
    @Volatile private var mediaRun: Pair<String, String>? = null
    private val media = chatMediaStore(context)
    private val decisionsClient = OpenRouterDecisionsClient()
    private val decisionReader = DecisionMediaReader(context.applicationContext)

    open suspend fun run(
        settings: AgentConfig,
        workspace: Workspace,
        prompt: String,
        model: CatalogModel,
        catalog: List<CatalogModel>,
        guide: SavedAgentSkill?,
        onUpdate: (List<RunUpdate>) -> Unit,
        onApproval: (ToolApproval) -> Unit,
        files: OpenRouterRunFiles = OpenRouterRunFiles(),
        onAppAction: (suspend (String, JSONObject) -> JSONObject)? = null,
        onCheckpoint: (RunCheckpoint) -> Unit = {},
    ): SdkRunResult = withContext(Dispatchers.Main.immediate) {
        check(activeRun == null)
        val direct = isOpenAiModel(model.id)
        val target = if (direct) AgentTarget.OpenAi else AgentTarget.OpenRouter
        if (direct && settings.openAiKey.isBlank()) {
            throw IOException("Add your OpenAI API key in Settings to use ${model.name}.")
        }
        if (target == AgentTarget.OpenRouter && settings.apiKey.isBlank()) {
            throw IOException("Add your OpenRouter API key in Settings to use ${model.name}, or choose an OpenAI (direct) model.")
        }
        approvedToolOrigins = if (settings.sdk.toolChoice == "none") emptySet() else
            (listOf(settings.mcpUrl) + settings.usableCustomTools().filter { it.handler == "webhook" }
                .map { it.value }).mapNotNull { it.toHttpUrlOrNull() }
                .map { Triple(it.scheme, it.host, it.port) }.toSet()
        val apiKey = if (direct) settings.openAiKey.trim() else settings.apiKey
        val run = ActiveRun(UUID.randomUUID().toString(), CompletableDeferred(), apiKey, target, model.id,
            settings.sdk.streamIdleSeconds?.toLong() ?: DEFAULT_STREAM_IDLE_SECONDS, onUpdate, onApproval,
            CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[Job])), onAppAction,
            miniApps = if (settings.miniApps && settings.sdk.toolChoice != "none") MiniAppTools(
                repository = miniAppRepository(context),
                libraries = MiniAppLibraries(File(context.applicationContext.cacheDir, "miniapp-libraries")),
                renderIcon = { svg, color, name -> MiniAppIconRenderer.renderSvgToPng(svg, color, name) },
            ) else null,
            decisions = if (decisionToolEnabled(settings) && settings.apiKey.isNotBlank()) DecisionToolRun(
                settings.decisionModel.ifBlank { DEFAULT_DECISION_MODEL }, workspace.id, files.media.map { it.media },
                settings.maxCost,
            ) else null,
            openRouterKey = settings.apiKey,
            openAi = if (direct) settings.openAiHostedTools() else null,
            onCheckpoint = onCheckpoint,
            modelWindows = (catalog + model).associate { it.id to it.contextLength },
            configuredOutput = settings.sdk.outputTokens,
            visionModels = (catalog + model).filter { "image" in it.inputModalities }.map { it.id }.toSet(),
            webhookHosts = if (settings.sdk.toolChoice == "none") emptySet() else settings.usableCustomTools()
                .filter { it.handler == "webhook" }.mapNotNull { it.value.toHttpUrlOrNull()?.host?.lowercase() }.toSet())
        try {
            val runtime = view ?: createWebView()
            try {
                withTimeout(15_000) { ready.await() }
            } catch (e: TimeoutCancellationException) {
                throw IOException("The Agent SDK did not start. Update Android System WebView and retry.", e)
            }
            activeRun = run
            mediaRun = run.id to workspace.id
            val request = withContext(Dispatchers.Default) {
                // Direct-provider credentials stay in Android. The SDK uses a placeholder with native transport.
                val runSettings = if (direct) settings.forOpenAiRun()
                    .copy(decisionsTool = run.decisions != null && settings.decisionsTool) else settings
                runtimeOptions(runSettings, workspace, prompt, model, catalog, guide, files, onAppAction != null, imageStore::dataUrl).put("id", run.id)
            }
            runtime.evaluateJavascript(
                "typeof globalThis.AgentRuntime?.start === 'function' && " +
                    "(globalThis.AgentRuntime.start($request), true)"
            ) { accepted ->
                if (accepted != "true") run.completion.completeExceptionally(
                    IOException("Android could not start the Agent SDK request."))
            }
            // No fixed time limit: a run that keeps making progress keeps going. The watchdog ends one that has gone
            // quiet, which the app then continues from its last checkpoint, and stops one at the long backstop.
            run.alive()
            val started = SystemClock.elapsedRealtime()
            val watchdog = run.actions.launch {
                while (isActive && !run.completion.isCompleted) {
                    delay(WATCHDOG_TICK_MILLIS)
                    val now = SystemClock.elapsedRealtime()
                    val problem = runStallProblem(now - started, now - run.lastActivity, run.waitingForUser > 0)
                    if (problem != null) {
                        runCatching {
                            android.util.Log.w("AgentHttp", "run-stalled id=${run.id} model=${run.model.redact(run.apiKey)}")
                        }
                        run.completion.completeExceptionally(problem)
                    }
                }
            }
            try {
                run.completion.await()
            } finally {
                watchdog.cancel()
            }
        } finally {
            if (!run.completion.isCompleted) view?.let { dispatch(it, "stop", run.id) }
            run.actions.cancel()
            transport.cancelRun(run.id)
            run.localScope.cancel()
            approvedToolOrigins = emptySet()
            if (mediaRun?.first == run.id) mediaRun = null
            if (activeRun?.id == run.id) activeRun = null
            if (!ready.isCompleted || ready.isCancelled) destroy()
        }
    }

    fun attach(container: FrameLayout) {
        if (host === container) return
        host = container
        view?.let { bindView(it, container) }
    }

    fun detach(container: FrameLayout) {
        if (host !== container) return
        view?.let(container::removeView)
        host = null
    }

    private fun bindView(runtime: WebView, container: FrameLayout) {
        (runtime.parent as? ViewGroup)?.removeView(runtime)
        container.addView(runtime, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    /**
     * Runs the agent's openrouter_decide tool. It is an "ask" tool in the runtime, so its answer goes back through
     * decide(), here straight from the decision model, without a dialog.
     */
    private fun decisionToolCall(runtime: WebView, runId: String, decision: String, args: JSONObject) {
        main.post {
            val run = activeRun ?: return@post
            if (runtime !== view || run.id != runId || run.completion.isCompleted) return@post
            val setup = run.decisions
            val overBudget = setup != null && decisionBudgetSpent(setup.maxCost, setup.runCost, setup.spent)
            run.waitingForUser++
            run.localScope.launch {
                var cost: Double? = null
                val reply = try {
                    if (setup == null) throw IOException("The decision tool is turned off in Settings.")
                    if (overBudget) throw IOException(DECISION_BUDGET_SPENT)
                    val attached = if (args.optBoolean("attached")) decisionReader.fromChat(media, setup.chatId, setup.media)
                        else emptyList()
                    val ask = decisionAskFromTool(args, setup.model, attached)
                    ask.problem()?.let { throw IOException(it) }
                    val result = decisionsClient.decide(run.openRouterKey, ask)
                    cost = result.cost
                    decisionToolReply(ask, result)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    decisionToolError(error.userMessage(run.openRouterKey).redact(run.apiKey))
                }
                val callCost = cost
                main.post {
                    // The cost joins the reply's cost when the run ends, and counts toward Max cost before then.
                    if (setup != null && callCost != null) setup.spent += callCost
                    run.waitingForUser = (run.waitingForUser - 1).coerceAtLeast(0)
                    run.alive()
                    if (runtime === view && activeRun?.id == run.id) dispatch(runtime, "decide", run.id, decision, true, reply)
                }
            }
        }
    }

    fun decide(decision: String, accept: Boolean, answer: String) {
        val run = activeRun ?: return
        run.waitingForUser = (run.waitingForUser - 1).coerceAtLeast(0)
        run.alive()
        view?.let { dispatch(it, "decide", run.id, decision, accept, answer) }
    }

    fun destroy() {
        activeRun?.let { transport.cancelRun(it.id); it.completion.cancel() }
        view?.let {
            it.removeJavascriptInterface("AndroidAgent")
            it.stopLoading()
            (it.parent as? ViewGroup)?.removeView(it)
            it.destroy()
        }
        view = null
        ready = CompletableDeferred()
    }

    @SuppressLint("SetJavaScriptEnabled") // The only document and script are packaged read-only assets.
    private fun createWebView(): WebView {
        val runtime = WebView(context)
        ready = CompletableDeferred()
        view = runtime
        runtime.isFocusable = false
        runtime.importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
        runtime.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        host?.let { bindView(runtime, it) }
        runtime.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            javaScriptCanOpenWindowsAutomatically = false
        }
        runtime.addJavascriptInterface(EventBridge(runtime), "AndroidAgent")
        runtime.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(webView: WebView, request: WebResourceRequest): Boolean = true

            override fun shouldInterceptRequest(webView: WebView, request: WebResourceRequest): WebResourceResponse? {
                val url = request.url.toString()
                if (request.isForMainFrame) return if (url == ENTRY_URL) asset("index.html", "text/html") else denied()
                if (url == "$ORIGIN/agent.js") return asset("agent.js", "application/javascript")
                val target = url.toHttpUrlOrNull() ?: return denied()
                return if (target.isHttps && Triple(target.scheme, target.host, target.port) in approvedToolOrigins) {
                    null
                } else denied()
            }

            override fun onPageStarted(webView: WebView, url: String, favicon: Bitmap?) {
                if (url != ENTRY_URL) webView.stopLoading()
            }

            override fun onRenderProcessGone(webView: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (webView === view) {
                    val error = IOException("Android restarted the Agent SDK runtime.")
                    activeRun?.completion?.completeExceptionally(error)
                    ready.completeExceptionally(error)
                    view = null
                    (webView.parent as? ViewGroup)?.removeView(webView)
                    webView.destroy()
                }
                return true
            }

            override fun onReceivedError(webView: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) ready.completeExceptionally(IOException("Android could not load the Agent SDK."))
            }
        }
        runtime.loadUrl(ENTRY_URL)
        return runtime
    }

    private fun asset(name: String, type: String): WebResourceResponse =
        WebResourceResponse(type, "UTF-8", context.assets.open("agent/$name"))

    private fun denied() = WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden",
        emptyMap(), ByteArrayInputStream(ByteArray(0)))

    private fun dispatch(runtime: WebView, method: String, vararg args: Any) {
        val values = args.joinToString(",") { if (it is String) JSONObject.quote(it) else it.toString() }
        runtime.evaluateJavascript("globalThis.AgentRuntime?.$method($values); void 0", null)
    }

    private inner class EventBridge(private val runtime: WebView) {
        @JavascriptInterface
        fun requestHttp(runId: String, requestId: String, json: String) {
            val payload = if (json.length <= MAX_HISTORY_BYTES * 2) {
                runCatching { JSONObject(json) }.getOrNull()
            } else null
            val body = payload?.opt("body") as? String
            val route = when (payload?.optString("endpoint")) {
                "" -> AgentEndpoint.Responses
                "chatCompletions" -> AgentEndpoint.ChatCompletions
                else -> null
            }
            main.post {
                val run = activeRun ?: return@post
                if (runtime !== view || run.id != runId || run.completion.isCompleted) return@post
                val providerName = run.target.label.redact(run.apiKey)
                if (body == null || route == null) {
                    dispatch(runtime, "http", runId, requestId, "error", "The $providerName request is too large or invalid.")
                    return@post
                }
                if (run.target != AgentTarget.OpenRouter && route != AgentEndpoint.Responses) {
                    dispatch(runtime, "http", runId, requestId, "error",
                        "This tool uses OpenRouter, so it isn't available with OpenAI (direct) models.")
                    return@post
                }
                if (requestId in run.preparingHttp) return@post
                val preparation = run.actions.launch(start = CoroutineStart.LAZY) {
                    val target = run.target
                    val sent = try {
                        // Do this before provider conversion so both Responses and Chat tool pairs keep their IDs.
                        // Only use the archive path when the chat has a durable project-file callback.
                        val callback = run.onAppAction
                        val prepared = if (callback != null) run.toolBudgetMutex.withLock {
                            withContext(Dispatchers.Default) {
                                val wire = JSONObject(body).optString("model").ifBlank { run.model }
                                val window = run.modelWindows[wire] ?: run.modelWindows[wire.substringBeforeLast(':')]
                                    ?: run.modelWindows[run.model]
                                run.toolOutputBudget.prepare(body, window, run.configuredOutput) { path, text ->
                                    val saved = withContext(Dispatchers.Main.immediate) {
                                        callback("archive_tool_output", JSONObject().put("path", path).put("text", text))
                                    }
                                    check(saved.optBoolean("archived")) { "Tool output archive was not confirmed." }
                                }
                            }
                        } else null
                        if (prepared != null && prepared.capped + prepared.cleared > 0) {
                            run.onUpdate(listOf(RunUpdate.Tool(LiveTool("context-tool-archive", "Context budget", "completed",
                                "Archived/capped " + prepared.capped + " tool results; cleared " + prepared.cleared +
                                    " older results in the outgoing request."))))
                        }
                        val rawBounded = prepared?.body ?: body
                        val wireModel = JSONObject(rawBounded).optString("model").ifBlank { run.model }
                        val boundedBody = if (wireModel in run.visionModels) withContext(Dispatchers.IO) {
                            attachViewedImages(rawBounded) { ref ->
                                // Only this chat’s media, never drafts or arbitrary paths.
                                val chatId = mediaRun?.takeIf { it.first == run.id }?.second
                                if (chatId == null || !isMediaFileName(ref)) null else {
                                    val image = File(media.chatDir(chatId), ref)
                                    if (!image.isFile || image.length() > 1_500_000) null
                                    else "data:image/jpeg;base64," + java.util.Base64.getEncoder().encodeToString(image.readBytes())
                                }
                            }
                        } else rawBounded
                        when (target) {
                            AgentTarget.OpenAi -> openAiRequestBody(boundedBody, checkNotNull(run.openAi))
                            AgentTarget.OpenRouter -> boundedBody
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val detail = e.message.orEmpty().redact(run.apiKey).redact(run.openRouterKey)
                        dispatch(runtime, "http", runId, requestId, "error",
                            "Android could not prepare the $providerName request. $detail".trim())
                        return@launch
                    } finally {
                        run.preparingHttp.remove(requestId)
                    }
                    if (runtime !== view || activeRun !== run || run.completion.isCompleted) return@launch
                    val model = if (route == AgentEndpoint.Responses) run.model else
                        runCatching { JSONObject(body).optString("model").takeIf(String::isNotBlank) }.getOrNull()
                    // Native transport sees the actual wire payload, including SDK follow-up calls.
                    if (route == AgentEndpoint.Responses) {
                        val snapshot = runCatching {
                            val wire = JSONObject(sent).optString("model").ifBlank { run.model }
                            val window = run.modelWindows[wire] ?: run.modelWindows[wire.substringBeforeLast(':')]
                                ?: run.modelWindows[run.model]
                            val measured = measureContext(sent, window, run.configuredOutput)
                            val old = run.lastMeasured
                            val oldEstimate = run.measuredEstimate
                            val reconciled = if (old != null && oldEstimate != null && run.measuredModel == wire)
                                measured.copy(promptTokens = (old.promptTokens.toLong() + measured.promptTokens - oldEstimate)
                                    .coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()) else measured
                            run.measuredModel = wire
                            run.measuredEstimate = measured.promptTokens
                            reconciled
                        }.getOrNull()
                        if (snapshot != null) {
                            run.contextSnapshot = snapshot
                            run.onUpdate(listOf(RunUpdate.Context(snapshot)))
                            if (!run.warnedContext && snapshot.promptTokens >= snapshot.budget.warnAt) {
                                run.warnedContext = true
                                run.onUpdate(listOf(RunUpdate.Tool(LiveTool("context-warning", "Context budget", "warning",
                                    "Estimated context at ${snapshot.percent}% of usable window. Save durable state to PROGRESS.md."))))
                            }
                        }
                    }
                    transport.start(runId, requestId, run.apiKey, sent, model, run.idleSeconds, route, target) { kind, value ->
                        main.post {
                            if (runtime === view && activeRun?.id == runId) {
                                activeRun?.alive()
                                dispatch(runtime, "http", runId, requestId, kind, value)
                            }
                        }
                    }
                }
                run.preparingHttp[requestId] = preparation
                preparation.start()
            }
        }

        /** Local tools that run in Kotlin, such as mini apps. Replies arrive through AgentRuntime.local. */
        @JavascriptInterface
        fun local(runId: String, requestId: String, json: String) {
            main.post {
                val run = activeRun ?: return@post
                if (runtime !== view || run.id != runId || run.completion.isCompleted) return@post
                run.localScope.launch {
                    val result = try {
                        val request = JSONObject(json)
                        when (request.optString("tool")) {
                            // Saving can download libraries, so the tools run off the main thread.
                            "mini_app" -> run.miniApps?.let { tools -> withContext(Dispatchers.IO) { tools.handle(request) } }
                                ?: JSONObject().put("ok", false).put("error", "Mini apps are off in Settings.")
                            "webhook" -> withContext(Dispatchers.IO) { nativeWebhook.call(request, run.webhookHosts) }
                            "webhook_audit" -> withContext(Dispatchers.IO) {
                                request.optJSONObject("record")?.let { webhookAudit.append(it) }
                                JSONObject().put("ok", true)
                            }
                            else -> JSONObject().put("ok", false).put("error", "Unknown local tool.")
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        JSONObject().put("ok", false).put("error", "The tool failed: ${e.message ?: e}")
                    }
                    main.post {
                        if (runtime === view && activeRun?.id == runId) {
                            dispatch(runtime, "local", runId, requestId, result.toString())
                        }
                    }
                }
            }
        }

        /** Returns a stored attachment or image as a data URL ("url") or bare base64 ("b64"), or "" when it is gone. */
        @JavascriptInterface
        fun readMedia(runId: String, kind: String, file: String): String {
            val (id, chatId) = mediaRun ?: return ""
            if (id != runId || (kind != "url" && kind != "b64")) return ""
            return runCatching { media.encoded(chatId, file, kind == "url") }.getOrDefault("")
        }

        /** Saves a photo, document or recording from the run, returning its file name, or "" when it is not one. */
        @JavascriptInterface
        fun storeMedia(runId: String, kind: String, value: String): String {
            val (id, chatId) = mediaRun ?: return ""
            if (id != runId || (kind != "url" && kind != "b64") || value.length > MAX_HISTORY_BYTES * 2) return ""
            return runCatching { media.storeEncoded(chatId, value, kind == "url") }.getOrNull().orEmpty()
        }

        @JavascriptInterface
        fun readHttp(runId: String, requestId: String) = transport.read(runId, requestId)

        @JavascriptInterface
        fun cancelHttp(runId: String, requestId: String) {
            main.post {
                val run = activeRun ?: return@post
                if (runtime !== view || run.id != runId) return@post
                run.preparingHttp.remove(requestId)?.cancel()
                transport.cancel(runId, requestId)
            }
        }

        @JavascriptInterface
        fun post(json: String) {
            try {
                if (json.length > MAX_HISTORY_BYTES * 2) throw IOException("The agent response is too large.")
                val event = JSONObject(json)
                val id = event.optString("id")
                val handler: (ActiveRun) -> Unit = when (event.optString("type")) {
                    "ready" -> {
                        main.post { if (runtime === view) ready.complete(Unit) }
                        return
                    }
                    "updates" -> {
                        val updates = parseRunUpdates(event.getJSONArray("value"))
                        ({ run: ActiveRun ->
                            updates.filterIsInstance<RunUpdate.Usage>().lastOrNull()?.value?.cost
                                ?.let { cost -> run.decisions?.let { it.runCost = maxOf(it.runCost, cost) } }
                            run.onUpdate(updates)
                            for (update in updates.filterIsInstance<RunUpdate.Usage>()) {
                                val last = responseUsageDelta(run.cumulativeUsage, update.value)
                                run.cumulativeUsage = update.value
                                if (last.inputTokens > 0 || last.outputTokens > 0) {
                                    run.lastResponseUsage = last
                                    run.contextSnapshot?.let { snapshot ->
                                        val actual = snapshot.copy(promptTokens = last.inputTokens,
                                            estimated = snapshot.estimatedWindow, lastOutputTokens = last.outputTokens)
                                        run.lastMeasured = actual
                                        run.onUpdate(listOf(RunUpdate.Context(actual)))
                                    }
                                }
                            }
                        })
                    }
                    "approval" -> {
                        val value = event.getJSONObject("value")
                        if (value.optBoolean("asksUser") && value.optString("name") == DECISION_TOOL_NAME) {
                            val decision = value.getString("decision")
                            val args = value.optJSONObject("args") ?: JSONObject()
                            return@post decisionToolCall(runtime, id, decision, args)
                        }
                        val approval = ToolApproval(value.getString("decision"), value.getString("name"),
                            value.getJSONObject("args").toString(2), value.optString("url"), value.optBoolean("asksUser"),
                            value.optBoolean("savesSettings"))
                        ({ run: ActiveRun -> run.waitingForUser++; run.onApproval(approval) })
                    }
                    "app_request" -> {
                        val value = event.getJSONObject("value")
                        val request = value.getString("request")
                        val action = value.getString("name")
                        val args = value.getJSONObject("args")
                        ({ run: ActiveRun ->
                            run.waitingForUser++
                            run.actions.launch {
                                try {
                                    val callback = run.onAppAction ?: throw IOException("App tools are unavailable.")
                                    val result = callback(action, args)
                                    val bounded = run.toolBudgetMutex.withLock {
                                        withContext(Dispatchers.Default) {
                                            run.toolOutputBudget.ingestAppResult(action, run.id + ":" + request, result) { path, text ->
                                                val saved = withContext(Dispatchers.Main.immediate) {
                                                    callback("archive_tool_output", JSONObject().put("path", path).put("text", text))
                                                }
                                                check(saved.optBoolean("archived")) { "Tool output archive was not confirmed." }
                                            }
                                        }
                                    }
                                    if (activeRun === run && runtime === view) {
                                        if (bounded !== result) run.onUpdate(listOf(RunUpdate.Tool(LiveTool(
                                            "context-ingest-" + request, "Context budget", "completed",
                                            "Archived oversized " + action + " output before SDK ingestion."))))
                                        dispatch(runtime, "appResult", run.id, request, true, bounded)
                                    }
                                } catch (error: CancellationException) {
                                    throw error
                                } catch (error: Exception) {
                                    if (activeRun === run && runtime === view) {
                                        dispatch(runtime, "appResult", run.id, request, false,
                                            error.userMessage(run.apiKey).redact(run.openRouterKey))
                                    }
                                } finally {
                                    run.waitingForUser = (run.waitingForUser - 1).coerceAtLeast(0)
                                    run.alive()
                                }
                            }
                            Unit
                        })
                    }
                    "checkpoint" -> {
                        val checkpoint = parseRunCheckpoint(event.getJSONObject("value"), MAX_HISTORY_BYTES)
                        ({ run: ActiveRun -> run.onCheckpoint(checkpoint) })
                    }
                    "done" -> {
                        val value = event.getJSONObject("value")
                        val history = value.optJSONArray("history")?.toString()?.takeIf { it.length <= MAX_HISTORY_BYTES }
                        val state = (value.opt("state") as? String)?.takeIf { it.length <= MAX_HISTORY_BYTES }
                        val response = value.getJSONObject("response").toString()
                        ({ run: ActiveRun ->
                            try {
                                val result = SdkRunResult(parseAgentResult(response, run.lastResponseUsage), history, state)
                                val stop = result.result.stopClass
                                if (stop != StopClass.OTHER) run.onUpdate(listOf(RunUpdate.Tool(LiveTool(
                                    "stop-${stop.name}", stop.name, "stopped", stop.explanation))))
                                val spent = run.decisions?.spent ?: 0.0
                                run.completion.complete(if (spent > 0) result.copy(result = result.result.copy(
                                    usage = withDecisionCost(result.result.usage, spent))) else result)
                            } catch (e: Exception) {
                                val stop = classifyStop(null, null, e.message)
                                if (stop != StopClass.OTHER) run.onUpdate(listOf(RunUpdate.Tool(LiveTool(
                                    "stop-${stop.name}", stop.name, "stopped", stop.explanation))))
                                run.completion.completeExceptionally(e)
                            }
                            Unit
                        })
                    }
                    "error" -> {
                        val message = sdkErrorText(event.getString("value"))
                        ({ run: ActiveRun ->
                            val stop = classifyStop(null, null, message)
                            if (stop != StopClass.OTHER) run.onUpdate(listOf(RunUpdate.Tool(LiveTool(
                                "stop-${stop.name}", stop.name, "stopped", stop.explanation))))
                            run.completion.completeExceptionally(IOException((stop.explanation ?: message).redact(run.apiKey).redact(run.openRouterKey)))
                            Unit
                        })
                    }
                    else -> return
                }
                main.post {
                    val run = activeRun ?: return@post
                    if (runtime === view && run.id == id && !run.completion.isCompleted) {
                        run.alive()
                        handler(run)
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                main.post {
                    if (runtime === view) activeRun?.completion?.completeExceptionally(
                        if (e is IOException) e else IOException("Android received an invalid Agent SDK event.", e))
                }
            }
        }
    }
}

/** The SDK wraps transport failures as "Unexpected HTTP client error: Error: <text>". Keep only the text. */
internal fun sdkErrorText(message: String): String =
    message.replace(Regex("^Unexpected HTTP client error:\\s*(Error:\\s*)?"), "")

internal fun runtimeOptions(
    config: AgentConfig, workspace: Workspace, prompt: String, model: CatalogModel,
    catalog: List<CatalogModel> = listOf(model), guide: SavedAgentSkill? = null,
    files: OpenRouterRunFiles = OpenRouterRunFiles(), appActions: Boolean = false,
    imageUrl: ((ChatImage) -> String)? = null,
): JSONObject {
    val attachments = files.attachments
    val hasImageContext = workspace.messages.any { it.isUser && it.images.isNotEmpty() } || files.images.isNotEmpty()
    val rebuild = model.supportsImageInput && hasImageContext && !workspace.sdkIncludesImageContext
    val state = workspace.sdkState.takeUnless { rebuild }
    val history = when {
        state != null -> JSONArray()
        else -> workspace.sdkHistory?.takeUnless { rebuild }?.let { runCatching { JSONArray(it) }.getOrNull() }
            ?: transcriptHistory(workspace, model, imageUrl)
    }
    val selectedImageModel = config.imageModel.trim().takeIf(String::isNotEmpty)?.takeUnless(config::isModelDisabled)
    val sdk = if (files.generateImage && selectedImageModel != null) config.sdk.copy(toolChoice = "auto") else config.sdk
    val chosen = (listOf(model.id, config.sdk.followUpModel.trim()) +
        config.sdk.fallbackModels.split(',').map(String::trim)).filter(String::isNotBlank).toSet()
    val modelDetails = JSONObject()
    catalog.filter {
        it.id in chosen && !config.isModelDisabled(it.id) &&
            (!hasImageContext || !model.supportsImageInput || it.supportsImageInput)
    }.forEach {
        modelDetails.put(it.id, JSONObject().put("tools", it.supportsTools).put("parameters", JSONArray(it.parameters))
            .put("input", JSONArray(it.inputModalities)).put("output", JSONArray(it.outputModalities)))
    }
    val effectiveTools = if (config.sdk.toolChoice == "none") emptyList() else config.usableCustomTools()
    val skills = (listOfNotNull(guide) + config.savedSkills).filter { it.enabled }
    return JSONObject().put("apiKey", config.apiKey).put("model", model.id).put("history", history)
        .put("prompt", prompt).put("instructions", runInstructions(config))
        .put("sessionId", workspace.sessionId ?: workspace.id).put("state", state)
        .put("supportsImageInput", model.supportsImageInput)
        .put("imageInputs", JSONArray(if (model.supportsImageInput) files.images.map { checkNotNull(imageUrl)(it) } else emptyList()))
        .put("imageModel", selectedImageModel).put("generateImage", files.generateImage)
        .put("disabledModels", JSONArray(config.disabledModels))
        .put("shell", config.enableShellSandbox).put("containerId", files.projectSandbox ?: workspace.containerId)
        .put("imageGeneration", if (config.imageGeneration && config.sdk.toolChoice != "none") JSONObject()
            .put("model", config.imageModel.trim()).put("aspectRatio", config.imageAspect)
            .put("quality", config.imageQuality) else null)
        .put("domains", JSONArray(config.sandboxDomains())).put("webSearch", config.enableWebSearch)
        .put("dateTime", config.enableDateTime).put("webFetch", config.webFetch).put("deviceTools", config.deviceTools)
        .put("workspaceFiles", config.enableWorkspaceFiles).put("projectFolder", files.projectFolder)
        .put("appActions", appActions).put("github", appActions && files.github)
        .put("fileIds", JSONArray(attachments.map { it.id }))
        .put("attachmentNames", JSONArray(attachments.map { it.id.takeLast(8) + "-" + it.filename.substringAfterLast('/') }))
        .put("attachments", JSONArray(files.media.map { (item, text) ->
            JSONObject().put("kind", item.kind).put("file", item.file).put("name", item.name)
                .put("mimeType", item.mimeType).put("text", text)
        }))
        .put("miniApps", config.miniApps)
        .put("extraTools", runExtraTools(config.extraToolsJson, config.toggledServerTools(), config.sdk.toolChoice == "none",
            config.toggledServerToolParameters()))
        .put("mcpUrl", config.mcpUrl).put("mcpToken", config.mcpToken)
        .put("maxSteps", config.maxSteps).put("maxCost", config.maxCost)
        .put("temperature", config.temperature.takeIf { "temperature" in model.parameters })
        .put("baseTemperature", config.temperature)
        .put("sdk", JSONObject(Json.encodeToString(SdkSettings.serializer(), sdk.copy(advancedJson =
            advancedJsonWithPlugins(config.sdk.advancedJson, config.toggledPlugins(), needsPdfParser =
                files.media.any { it.media.kind == MEDIA_FILE } && "file" !in model.inputModalities))))
            // The runtime uses this flag to request automatic reasoning summaries.
            .put("showReasoning", config.sdk.showReasoning || config.sdk.saveReasoning))
        .put("modelDetails", modelDetails)
        .put("customTools", JSONArray(effectiveTools.map {
            JSONObject(Json.encodeToString(CustomAgentTool.serializer(), it))
        } + listOfNotNull(decisionToolSpec().takeIf { decisionToolEnabled(config) })))
        .put("skills", JSONArray(skills.map { JSONObject(Json.encodeToString(SavedAgentSkill.serializer(), it)) }))
}

private fun transcriptHistory(workspace: Workspace, model: CatalogModel, imageUrl: ((ChatImage) -> String)?): JSONArray {
    val entries = workspace.messages.filter { !it.isError && !it.isModerated &&
        (it.text.isNotBlank() || it.images.isNotEmpty() || it.media.isNotEmpty()) }
    val attachments = if (model.supportsImageInput && imageUrl != null) {
        var remaining = (MAX_CHAT_IMAGE_BYTES * 4 / 3).toInt()
        entries.asReversed().asSequence().filter { it.isUser }.flatMap { it.images }
            .take(MAX_CHAT_IMAGES).mapNotNull { image ->
                val url = runCatching { imageUrl(image) }.getOrNull()?.takeIf { it.length <= remaining }
                    ?: return@mapNotNull null
                remaining -= url.length
                image.id to url
            }.toMap()
    } else emptyMap()
    return JSONArray(entries.map { entry ->
        val urls = entry.images.mapNotNull { attachments[it.id] } +
            if (entry.isUser && model.supportsImageInput) entry.media.filter { it.kind == MEDIA_IMAGE }
                .map { "oratt:url:${it.file}" } else emptyList()
        val message = JSONObject().put("type", "message").put("role", if (entry.isUser) "user" else "assistant")
        if (urls.isEmpty()) message.put("content", entry.text) else {
            val parts = JSONArray().put(JSONObject().put("type", "input_text").put("text", entry.text))
            urls.forEach { parts.put(JSONObject().put("type", "input_image").put("imageUrl", it).put("detail", "auto")) }
            message.put("content", parts)
        }
    })
}
