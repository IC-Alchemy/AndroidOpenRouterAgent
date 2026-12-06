package com.example.openrouteragent.data.swarm

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException

/** A non-2xx reply from the swarm server; 409 means the run is no longer active, 404/405 mean the endpoint doesn't exist.
 *  [error] and [reason] are the server's `error` / `reason` fields when the body was JSON (e.g. 502 `proposal_failed`).
 *  [costUsd] is its `costUsd` when it sent one: a failed summary that was already billed says what it cost (null means nothing was billed).
 *  [detail] is the first of a 400's `details` as "path: message", e.g. "deliverable.files.0: use a relative path such as index.html". */
internal class SwarmHttpException(val code: Int, val error: String? = null, val reason: String? = null, val costUsd: Double? = null,
    val detail: String? = null) : IOException("Swarm server HTTP $code")

internal class SwarmApiClient(private val server: SwarmServer, client: OkHttpClient = OkHttpClient(),
    allowHttpForTests: Boolean = false) {
    private val base = server.baseUrl.trim().toHttpUrl().also {
        require((it.isHttps || allowHttpForTests) && it.username.isEmpty() && it.password.isEmpty() && it.query == null && it.fragment == null) { "Use an HTTPS server URL without credentials or query parameters." }
    }
    // Never follow redirects with the user's credentials, and never install a logging interceptor.
    internal val http = client.newBuilder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    /** Planning waits on a model reply, which a reasoning model can take well over 30 s to give. The contract allows 120 s. */
    internal val planningHttp = http.newBuilder().readTimeout(120, TimeUnit.SECONDS).callTimeout(150, TimeUnit.SECONDS).build()
    /** A summary waits on a model call the server may retry for minutes, and sends nothing until it is done. The caller can cancel it. */
    internal val summaryHttp = http.newBuilder().readTimeout(10, TimeUnit.MINUTES).callTimeout(11, TimeUnit.MINUTES).build()
    init { require(server.secret.isNotBlank() && server.secret.none { it < ' ' || it == '\u007f' }) { "Enter a valid swarm dev secret." } }
    internal fun request(vararg path: String, after: Long? = null): Request.Builder {
        val url = base.newBuilder().apply {
            path.forEach { addPathSegment(it) }
            after?.let { addQueryParameter("afterEventId", it.toString()) }
        }.build()
        return Request.Builder().url(url).header("X-Swarm-Dev-Secret", server.secret)
    }
    private fun body(value: String) = value.toRequestBody("application/json".toMediaType())
    private fun failure(response: Response): SwarmHttpException {
        val body = runCatching { swarmJson.parseToJsonElement(response.body.string()).jsonObject }.getOrNull()
        fun text(key: String) = runCatching { body?.get(key)?.jsonPrimitive?.contentOrNull }.getOrNull()
        val cost = runCatching { body?.get("costUsd")?.jsonPrimitive?.doubleOrNull }.getOrNull()?.takeIf { it.isFinite() && it >= 0 }
        val detail = runCatching {
            body?.get("details")?.jsonArray?.firstOrNull()?.jsonObject?.let { d ->
                listOf("path", "message").mapNotNull { d[it]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
                    .joinToString(": ").take(200).ifEmpty { null }
            }
        }.getOrNull()
        return SwarmHttpException(response.code, text("error"), text("reason"), cost, detail)
    }
    private suspend inline fun <reified T> execute(request: Request, client: OkHttpClient = http): T = withContext(Dispatchers.IO) {
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw failure(response)
            swarmJson.decodeFromString<T>(response.body.string())
        }
    }
    suspend fun health(): SwarmHealth = execute(request("health").build())
    /*
     * Every call that runs a model carries the selected provider's credentials ([SwarmProvider.applyTo]): the OpenRouter key as
     * X-OpenRouter-Key, or another provider's API base and key as X-Provider-Base-Url and X-Provider-Key, never both. The
     * String-key overloads are OpenRouter's.
     */
    suspend fun launch(spec: SwarmLaunch, key: String): SwarmRun = launch(spec, SwarmProvider.openRouter(key))
    suspend fun launch(spec: SwarmLaunch, provider: SwarmProvider): SwarmRun = execute(launchRequest(spec, provider))
    internal fun launchRequest(spec: SwarmLaunch, key: String): Request = launchRequest(spec, SwarmProvider.openRouter(key))
    internal fun launchRequest(spec: SwarmLaunch, provider: SwarmProvider): Request {
        val launch = spec.copy(goal = withAndroidMiniAppTarget(spec.goal, spec.deliverable?.type))
        return provider.applyTo(request("v1","swarms")).post(body(swarmJson.encodeToString(launch))).build()
    }
    /** Asks the server to improve the prompt into a plan and propose a team. Starts no run. See docs/swarm-plan-review.md. */
    suspend fun propose(spec: SwarmProposalRequest, key: String): SwarmProposal = propose(spec, SwarmProvider.openRouter(key))
    suspend fun propose(spec: SwarmProposalRequest, provider: SwarmProvider): SwarmProposal =
        execute(proposeRequest(spec, provider), planningHttp)
    internal fun proposeRequest(spec: SwarmProposalRequest, key: String): Request = proposeRequest(spec, SwarmProvider.openRouter(key))
    internal fun proposeRequest(spec: SwarmProposalRequest, provider: SwarmProvider): Request {
        val proposal = spec.copy(prompt = withAndroidMiniAppTarget(spec.prompt, spec.outputType))
        return provider.applyTo(request("v1","swarms","proposals")).post(body(swarmJson.encodeToString(proposal))).build()
    }
    suspend fun library(): SwarmLibrary = execute(libraryRequest())
    internal fun libraryRequest(): Request = request("v1","catalog").build()
    suspend fun plan(request: PlanRequest, key: String): TeamPlan = plan(request, SwarmProvider.openRouter(key))
    suspend fun plan(request: PlanRequest, provider: SwarmProvider): TeamPlan = execute(planRequest(request, provider), planningHttp)
    internal fun planRequest(plan: PlanRequest, key: String): Request = planRequest(plan, SwarmProvider.openRouter(key))
    internal fun planRequest(plan: PlanRequest, provider: SwarmProvider): Request =
        provider.applyTo(request("v1","swarms","plan")).post(body(swarmJson.encodeToString(plan))).build()
    suspend fun continueRun(id: String, request: ContinueRequest, key: String): SwarmRun =
        continueRun(id, request, SwarmProvider.openRouter(key))
    suspend fun continueRun(id: String, request: ContinueRequest, provider: SwarmProvider): SwarmRun =
        execute(continueRequest(id, request, provider))
    internal fun continueRequest(id: String, request: ContinueRequest, key: String): Request =
        continueRequest(id, request, SwarmProvider.openRouter(key))
    internal fun continueRequest(id: String, request: ContinueRequest, provider: SwarmProvider): Request =
        provider.applyTo(request("v1","swarms",id,"continue")).post(body(swarmJson.encodeToString(request))).build()
    /** Every run on the server, newest first (the replay library). */
    suspend fun runs(): List<RunListItem> = execute(runsRequest())
    internal fun runsRequest(): Request = request("v1","swarms").build()
    /** One run as the replay player's bundle, exactly as the server sent it (a live run too: the bundle says `inProgress`). */
    suspend fun bundleJson(id: String): String = text(bundleRequest(id))
    internal fun bundleRequest(id: String): Request = request("v1","swarms",id,"bundle").build()
    /**
     * Asks the server for an AI summary of a run with [model], paid by [provider]'s key. Returns the server's RunSummary JSON as sent
     * (it includes `costUsd` and `uptoEventId`). A failure is a [SwarmHttpException]: 502 `summary_failed` carries `reason` and, when
     * the failed attempt was billed, `costUsd`, so the caller can show what it cost. The key goes only in a header and is never logged
     * or kept.
     */
    suspend fun summarize(id: String, model: String, key: String): String = summarize(id, model, SwarmProvider.openRouter(key))
    suspend fun summarize(id: String, model: String, provider: SwarmProvider): String =
        text(summaryRequest(id, model, provider), summaryHttp)
    internal fun summaryRequest(id: String, model: String, key: String): Request =
        summaryRequest(id, model, SwarmProvider.openRouter(key))
    internal fun summaryRequest(id: String, model: String, provider: SwarmProvider): Request {
        // A missing key, or one OkHttp would quote in its error as a bad header value, is refused here first.
        provider.problem?.let { throw IllegalArgumentException(it) }
        require(model.isNotBlank()) { "Choose a model for the summary." }
        return provider.applyTo(request("v1","swarms",id,"summary"))
            .post(body(buildJsonObject { put("model", model.trim()) }.toString())).build()
    }
    /** A reply body as text. Cancelling the caller cancels the HTTP call, even while the body is still arriving. */
    private suspend fun text(request: Request, client: OkHttpClient = http): String = suspendCancellableCoroutine { cont ->
        val call = client.newCall(request)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { if (cont.isActive) cont.resumeWithException(e) }
            override fun onResponse(call: Call, response: Response) {
                val result = runCatching { response.use { if (!it.isSuccessful) throw failure(it); it.body.string() } }
                if (cont.isActive) cont.resumeWith(result)
            }
        })
    }
    suspend fun snapshot(id: String): SwarmSnapshot = execute(request("v1","swarms",id,"snapshot").build())
    /** The run's end result: its files, the one to open first, and what the download will be. 404 `run_not_found` for an unknown run. */
    suspend fun result(id: String): SwarmResult = execute(resultRequest(id))
    internal fun resultRequest(id: String): Request = request("v1","swarms",id,"result").build()
    /** The whole result (one file, or a zip of all of them) written to [target]. */
    suspend fun downloadResult(id: String, target: File) = download(resultDownloadRequest(id), target)
    internal fun resultDownloadRequest(id: String): Request = request("v1","swarms",id,"result","download").build()
    /**
     * The result as a `.miniapp` archive (manifest.json, index.html and the deliverable's other files) written to [target], for
     * [com.example.openrouteragent.MiniAppRepository.inspectImport]. 404 `not_a_miniapp` when the result isn't one.
     */
    suspend fun downloadResultMiniApp(id: String, target: File) = download(resultMiniAppRequest(id), target)
    internal fun resultMiniAppRequest(id: String): Request = request("v1","swarms",id,"result","miniapp").build()
    /** One file of the result by its path, written to [target]. */
    suspend fun downloadResultFile(id: String, path: String, target: File) = download(resultFileRequest(id, path), target)
    internal fun resultFileRequest(id: String, path: String): Request {
        val base = request("v1","swarms",id,"result","file").build()
        return base.newBuilder().url(base.url.newBuilder().addQueryParameter("path", path).build()).build()
    }
    /** A result can be a few MB and the server zips it first, so this allows longer than a normal call. */
    private val downloadHttp = http.newBuilder().readTimeout(60, TimeUnit.SECONDS).callTimeout(5, TimeUnit.MINUTES).build()
    /**
     * Streams a reply body to [target] through a temporary file, so a failed or cancelled download never leaves half a file behind.
     * Cancelling the caller cancels the HTTP call.
     */
    private suspend fun download(request: Request, target: File) {
        val call = downloadHttp.newCall(request)
        val response = suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) { if (cont.isActive) cont.resumeWithException(e) }
                override fun onResponse(call: Call, response: Response) {
                    if (cont.isActive) cont.resumeWith(Result.success(response)) else response.close()
                }
            })
        }
        withContext(Dispatchers.IO) {
            response.use {
                if (!it.isSuccessful) throw failure(it)
                val temp = File(target.parentFile, target.name + ".part")
                try {
                    temp.outputStream().use { out -> it.body.byteStream().copyTo(out) }
                    if (!temp.renameTo(target)) { target.delete(); if (!temp.renameTo(target)) throw IOException("Couldn't save the download.") }
                } finally { temp.delete() }
            }
        }
    }
    /** Commands cancel their HTTP call when the caller gives up, so a timeout around them really returns on time. */
    private suspend fun command(request: Request) {
        val call = http.newCall(request)
        val response = suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) { if (cont.isActive) cont.resumeWith(Result.failure(e)) }
                override fun onResponse(call: Call, response: Response) {
                    if (cont.isActive) cont.resumeWith(Result.success(response)) else response.close()
                }
            })
        }
        response.use { if (!it.isSuccessful) throw failure(it) }
    }
    suspend fun interject(id: String, action: SwarmInterject) = command(request("v1","swarms",id,"interject").post(body(swarmJson.encodeToString(action))).build())
    suspend fun stop(id: String) = command(request("v1","swarms",id,"stop").post(body("{}")).build())
}
