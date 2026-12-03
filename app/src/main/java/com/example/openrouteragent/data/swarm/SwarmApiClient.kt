package com.example.openrouteragent.data.swarm

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/** A non-2xx answer from the swarm server; [code] lets callers tell "endpoint missing" (404) apart. */
internal class SwarmHttpException(val code: Int) : IOException("Swarm server HTTP $code")

internal class SwarmApiClient(private val server: SwarmServer, client: OkHttpClient = OkHttpClient()) {
    private val base = server.baseUrl.trim().toHttpUrl().also {
        require(it.isHttps && it.username.isEmpty() && it.password.isEmpty() && it.query == null && it.fragment == null) { "Use an HTTPS server URL without credentials or query parameters." }
    }
    // Never follow redirects with the user's credentials, and never install a logging interceptor.
    internal val http = client.newBuilder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    // Planning runs a model on the server before answering, so it gets more time than the other calls.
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
    private suspend inline fun <reified T> execute(request: Request, client: OkHttpClient = http): T = withContext(Dispatchers.IO) {
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw SwarmHttpException(response.code)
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
    /** Asks the server to improve the prompt into a plan and propose a team. Starts no run. */
    suspend fun propose(spec: SwarmProposalRequest, key: String): SwarmProposal {
        require(key.isNotBlank()) { "Connect an OpenRouter key first." }
        return execute(proposeRequest(spec, key), planningHttp)
    }
    internal fun proposeRequest(spec: SwarmProposalRequest, key: String): Request =
        request("v1","swarms","proposals").header("X-OpenRouter-Key", key)
            .post(body(swarmJson.encodeToString(spec))).build()
    suspend fun snapshot(id: String): SwarmSnapshot = execute(request("v1","swarms",id,"snapshot").build())
    private suspend fun command(request: Request) = withContext(Dispatchers.IO) {
        http.newCall(request).execute().use { if (!it.isSuccessful) throw SwarmHttpException(it.code) }
    }
    suspend fun interject(id: String, action: SwarmInterject) = command(request("v1","swarms",id,"interject").post(body(swarmJson.encodeToString(action))).build())
    suspend fun stop(id: String) = command(request("v1","swarms",id,"stop").post(body("{}")).build())
}
