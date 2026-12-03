package com.example.openrouteragent.data.swarm

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.TimeUnit

/** A non-2xx reply from the swarm server; 409 means the run is no longer active, 404/405 mean the endpoint doesn't exist.
 *  [error] and [reason] are the server's `error` / `reason` fields when the body was JSON (e.g. 502 `proposal_failed`). */
internal class SwarmHttpException(val code: Int, val error: String? = null, val reason: String? = null) : IOException("Swarm server HTTP $code")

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
        return SwarmHttpException(response.code, text("error"), text("reason"))
    }
    private suspend inline fun <reified T> execute(request: Request, client: OkHttpClient = http): T = withContext(Dispatchers.IO) {
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw failure(response)
            swarmJson.decodeFromString<T>(response.body.string())
        }
    }
    suspend fun health(): SwarmHealth = execute(request("health").build())
    suspend fun launch(spec: SwarmLaunch, key: String): SwarmRun {
        require(key.isNotBlank()) { "Connect an OpenRouter key first." }
        return execute(launchRequest(spec, key))
    }
    internal fun launchRequest(spec: SwarmLaunch, key: String): Request =
        request("v1","swarms").header("X-OpenRouter-Key", key)
            .post(body(swarmJson.encodeToString(spec))).build()
    /** Asks the server to improve the prompt into a plan and propose a team. Starts no run. See docs/swarm-plan-review.md. */
    suspend fun propose(spec: SwarmProposalRequest, key: String): SwarmProposal {
        require(key.isNotBlank()) { "Connect an OpenRouter key first." }
        return execute(proposeRequest(spec, key), planningHttp)
    }
    internal fun proposeRequest(spec: SwarmProposalRequest, key: String): Request =
        request("v1","swarms","proposals").header("X-OpenRouter-Key", key)
            .post(body(swarmJson.encodeToString(spec))).build()
    suspend fun library(): SwarmLibrary = execute(libraryRequest())
    internal fun libraryRequest(): Request = request("v1","catalog").build()
    suspend fun plan(request: PlanRequest, key: String): TeamPlan {
        require(key.isNotBlank()) { "Connect an OpenRouter key first." }
        return execute(planRequest(request, key), planningHttp)
    }
    internal fun planRequest(plan: PlanRequest, key: String): Request =
        request("v1","swarms","plan").header("X-OpenRouter-Key", key).post(body(swarmJson.encodeToString(plan))).build()
    suspend fun continueRun(id: String, request: ContinueRequest, key: String): SwarmRun {
        require(key.isNotBlank()) { "Connect an OpenRouter key first." }
        return execute(continueRequest(id, request, key))
    }
    internal fun continueRequest(id: String, request: ContinueRequest, key: String): Request =
        request("v1","swarms",id,"continue").header("X-OpenRouter-Key", key).post(body(swarmJson.encodeToString(request))).build()
    suspend fun snapshot(id: String): SwarmSnapshot = execute(request("v1","swarms",id,"snapshot").build())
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
