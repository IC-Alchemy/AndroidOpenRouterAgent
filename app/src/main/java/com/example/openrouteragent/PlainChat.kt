package com.example.openrouteragent

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit

/*
 * Plain chat: Chat Completions calls without tools, outside the agent run. The side conversation, Conversation mode,
 * chat titles, mini apps and creating with AI each build their own request body and use the reply their own way. This
 * file owns the rest: headers, the call and its cancellation, size limits, error text, key redaction, reply text and
 * usage.
 */

/** The HTTP client for streamed replies. Reads are long, because one reply may take minutes to stream. */
internal fun chatHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(25, TimeUnit.SECONDS)
    .writeTimeout(1, TimeUnit.MINUTES)
    .readTimeout(3, TimeUnit.MINUTES)
    .callTimeout(15, TimeUnit.MINUTES)
    .retryOnConnectionFailure(false)
    .followRedirects(false)
    .build()

/**
 * A plain-chat request failed; the message is ready to show and holds no API key. [code] is the HTTP status when the
 * provider rejected the request.
 */
internal class ChatRequestException(message: String, val code: Int? = null, cause: Throwable? = null) :
    IOException(message, cause)

/** Hides a key in a message that may reach the screen. */
internal fun String.redact(secret: String): String = if (secret.isBlank()) this else replace(secret.trim(), "[API key]")

/** The POST for a plain-chat call. Attribution headers go to OpenRouter only. */
internal fun plainChatRequest(
    url: String,
    apiKey: String,
    openRouter: Boolean,
    body: JSONObject,
    accept: String = "application/json",
): Request {
    val builder = Request.Builder().url(url)
        .header("Authorization", "Bearer $apiKey")
        .header("Accept", accept)
    if (openRouter) builder.openRouterAttribution()
    return builder.post(body.toString().toRequestBody("application/json".toMediaType())).build()
}

/** Sends one request without streaming and returns the reply's text. A reply over [maxBytes] is refused. */
internal suspend fun completeChat(
    http: OkHttpClient,
    request: Request,
    provider: String,
    apiKey: String,
    maxBytes: Long,
): String = chatCall(http, request, provider, apiKey) { response ->
    val source = response.body.source()
    if (source.request(maxBytes + 1)) {
        throw ChatRequestException("$provider response exceeded ${maxBytes / 1_000_000} MB.")
    }
    chatReplyText(source.readUtf8(), provider, apiKey)
}

/**
 * Streams one reply and returns it whole. [onText] receives the reply so far as it arrives. Cancelling the calling
 * coroutine cancels the HTTP call.
 */
internal suspend fun streamChatCompletion(
    http: OkHttpClient,
    request: Request,
    provider: String,
    apiKey: String,
    onText: (String) -> Unit,
): SideReply = chatCall(http, request, provider, apiKey) { response ->
    val source = response.body.source()
    val reader = SideStreamReader(onText)
    while (!reader.done) {
        currentCoroutineContext().ensureActive()
        val line = source.readUtf8Line() ?: break
        try {
            reader.line(line)
        } catch (e: IOException) {
            throw ChatRequestException((e.message ?: "$provider returned an error.").redact(apiKey))
        }
    }
    try {
        reader.result()
    } catch (e: IOException) {
        throw ChatRequestException(e.message ?: "$provider returned an empty reply.")
    }
}

/**
 * Runs [request] and hands a successful response to [read]. A rejected request or a network failure becomes a
 * [ChatRequestException]. Cancelling the calling coroutine cancels the HTTP call.
 */
private suspend fun <T> chatCall(
    http: OkHttpClient,
    request: Request,
    provider: String,
    apiKey: String,
    read: suspend (Response) -> T,
): T {
    val call = http.newCall(request)
    return coroutineScope {
        // The read below blocks a thread, so cancelling the coroutine cancels the call to unblock it.
        // UNDISPATCHED so the watcher is waiting before anything can cancel it.
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { call.cancel() }
        }
        try {
            withContext(Dispatchers.IO) {
                try {
                    call.execute().use { response ->
                        if (!response.isSuccessful) {
                            val detail = runCatching { chatErrorDetail(JSONObject(response.peekBody(8192).string())) }
                                .getOrNull() ?: response.message.ifBlank { "Request failed." }
                            throw ChatRequestException(
                                "$provider HTTP ${response.code}. ${detail.redact(apiKey)}", response.code)
                        }
                        read(response)
                    }
                } catch (e: ChatRequestException) {
                    throw e
                } catch (e: IOException) {
                    ensureActive() // a cancelled call surfaces as CancellationException, not an error
                    // InterruptedIOException covers both socket timeouts and the whole-call timeout.
                    throw ChatRequestException(if (e is InterruptedIOException) "$provider timed out."
                        else "Could not connect to $provider. Check your connection.", cause = e)
                }
            }
        } finally {
            watcher.cancel()
        }
    }
}

/** The provider's error in an HTTP error body or a whole reply: `error`, or a `message` sent instead of choices. */
internal fun chatErrorDetail(payload: JSONObject): String? = sideStreamError(payload)
    ?: (payload.opt("message") as? String)?.takeIf { it.isNotBlank() && payload.optJSONArray("choices") == null }

/** The text of a whole (not streamed) reply. Throws [ChatRequestException] when there is none to use. */
internal fun chatReplyText(body: String, provider: String, apiKey: String): String {
    fun fail(message: String): Nothing = throw ChatRequestException(message.redact(apiKey))
    val payload = runCatching { JSONObject(body) }
        .getOrElse { throw ChatRequestException("$provider returned an invalid JSON response.", cause = it) }
    chatErrorDetail(payload)?.let { fail(it) }
    val choice = payload.optJSONArray("choices")?.optJSONObject(0) ?: fail("$provider returned no completion choices.")
    val message = choice.optJSONObject("message") ?: fail("$provider returned no completion message.")
    return contentText(message.opt("content")).ifBlank {
        fail(contentText(message.opt("refusal")).ifBlank { "$provider returned an empty completion." })
    }
}

private fun contentText(value: Any?): String = when (value) {
    is String -> value
    is JSONArray -> (0 until value.length()).mapNotNull(value::optJSONObject)
        .filter { it.optString("type") in setOf("text", "output_text") }
        .joinToString("") { it.optString("text") }
    else -> ""
}

/** What a finished streamed request gave back. */
internal data class SideReply(val text: String, val model: String?, val usage: TokenUsage?)

/**
 * Reads a Chat Completions stream line by line (server-sent events). Text deltas go to [onText] as they arrive;
 * an error sent inside the stream throws. Comment lines such as OpenRouter's keep-alives are skipped.
 */
internal class SideStreamReader(private val onText: (String) -> Unit = {}) {
    private val text = StringBuilder()
    private var model: String? = null
    private var usage: TokenUsage? = null
    var done = false
        private set

    fun line(raw: String) {
        val line = raw.trimEnd('\r')
        if (done || !line.startsWith("data:")) return
        val data = line.removePrefix("data:").trim()
        if (data.isEmpty()) return
        if (data == "[DONE]") {
            done = true
            return
        }
        val chunk = runCatching { JSONObject(data) }.getOrNull() ?: return
        sideStreamError(chunk)?.let { throw IOException(it) }
        chunk.optString("model").takeIf(String::isNotBlank)?.let { model = it }
        chunk.optJSONObject("usage")?.let { usage = parseSideUsage(it) ?: usage }
        val choice = chunk.optJSONArray("choices")?.optJSONObject(0) ?: return
        val delta = choice.optJSONObject("delta") ?: choice.optJSONObject("message")
        val content = delta?.opt("content")
        if (content is String && content.isNotEmpty()) {
            text.append(content)
            onText(text.toString())
        }
        if (choice.optString("finish_reason") == "error") throw IOException("The model stopped with an error.")
    }

    fun result(): SideReply {
        if (text.isBlank()) throw IOException("The model returned an empty reply.")
        return SideReply(text.toString(), model, usage)
    }
}

internal fun sideStreamError(payload: JSONObject): String? = when (val error = payload.opt("error")) {
    is JSONObject -> error.optString("message").ifBlank { "The provider returned an error." }
    is String -> error.takeIf(String::isNotBlank)
    else -> null
}

internal fun parseSideUsage(usage: JSONObject): TokenUsage? {
    if (!usage.has("prompt_tokens") && !usage.has("completion_tokens")) return null
    val input = usage.optInt("prompt_tokens")
    val output = usage.optInt("completion_tokens")
    return TokenUsage(
        inputTokens = input,
        outputTokens = output,
        totalTokens = usage.optInt("total_tokens", input + output),
        cost = if (usage.has("cost") && !usage.isNull("cost")) usage.optDouble("cost").takeUnless(Double::isNaN) else null,
        cachedTokens = usage.optJSONObject("prompt_tokens_details")?.optInt("cached_tokens") ?: 0,
        reasoningTokens = usage.optJSONObject("completion_tokens_details")?.optInt("reasoning_tokens") ?: 0,
    )
}
