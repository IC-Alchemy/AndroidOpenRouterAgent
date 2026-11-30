package com.example.openrouteragent

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/*
 * The streamed Chat Completions transport shared by the side conversation and Conversation mode. Both send plain chat
 * without tools and read the same server-sent event stream, so they differ only in the request they build: this file
 * owns the call, the line-by-line read and the error text.
 */

/** The HTTP client for plain-chat requests. Reads are long, because one reply may take minutes to stream. */
internal fun chatHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(25, TimeUnit.SECONDS)
    .writeTimeout(1, TimeUnit.MINUTES)
    .readTimeout(3, TimeUnit.MINUTES)
    .callTimeout(15, TimeUnit.MINUTES)
    .retryOnConnectionFailure(false)
    .followRedirects(false)
    .build()

/** A plain-chat request failed; the message is ready to show and holds no API key. */
internal class SideRequestException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** The text with [key] replaced, so a provider that echoes the key back in an error can't leak it into the UI. */
internal fun String.withoutKey(key: String): String = if (key.isBlank()) this else replace(key, "[API key]")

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
): SideReply {
    val key = apiKey.trim()
    val call = http.newCall(request)
    return coroutineScope {
        // The read below blocks a thread, so cancelling the coroutine cancels the call to unblock it.
        // UNDISPATCHED so the watcher is waiting before anything can cancel it.
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { call.cancel() }
        }
        try { withContext(Dispatchers.IO) { readChatStream(call, provider, key, onText) } } finally { watcher.cancel() }
    }
}

private suspend fun readChatStream(
    call: Call,
    provider: String,
    key: String,
    onText: (String) -> Unit,
): SideReply {
    return try {
        call.execute().use { response ->
            if (!response.isSuccessful) {
                val detail = runCatching { sideStreamError(JSONObject(response.peekBody(8192).string())) }
                    .getOrNull() ?: response.message.ifBlank { "Request failed." }
                throw SideRequestException("$provider HTTP ${response.code}. ${detail.withoutKey(key)}")
            }
            val source = response.body.source()
            val reader = SideStreamReader(onText)
            while (!reader.done) {
                currentCoroutineContext().ensureActive()
                val line = source.readUtf8Line() ?: break
                try {
                    reader.line(line)
                } catch (e: IOException) {
                    throw SideRequestException((e.message ?: "$provider returned an error.").withoutKey(key))
                }
            }
            try {
                reader.result()
            } catch (e: IOException) {
                throw SideRequestException(e.message ?: "$provider returned an empty reply.")
            }
        }
    } catch (e: SideRequestException) {
        throw e
    } catch (e: IOException) {
        currentCoroutineContext().ensureActive() // a cancelled call surfaces as CancellationException, not an error
        throw SideRequestException(if (e is java.net.SocketTimeoutException) "$provider timed out."
            else "Could not reach $provider. Check your connection.", e)
    }
}
