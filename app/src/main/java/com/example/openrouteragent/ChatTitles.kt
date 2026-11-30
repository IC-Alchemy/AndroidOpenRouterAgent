package com.example.openrouteragent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** The model that writes chat titles: DeepSeek, the same as the default chat model. */
internal const val TITLE_MODEL = DEFAULT_MODEL
internal const val MAX_TITLE_LENGTH = 60

private const val TITLE_INSTRUCTIONS = "You name chat conversations for a history list.\n" +
    "Reply with a title of 2 to 6 words that says what the conversation is about. Nothing else.\n" +
    "Plain words in the language of the message. No quotes, no ending punctuation, no emoji, no \"Title:\" label."

/**
 * Short chat titles. A new chat is titled from its first prompt right away; then one cheap, non-streaming call asks
 * DeepSeek on OpenRouter for a short title. It never throws: no key, an error or an empty reply all give "".
 */
internal class ChatTitler(
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build(),
    private val baseUrl: HttpUrl = "https://openrouter.ai/api/v1/".toHttpUrl(),
) {
    suspend fun suggest(apiKey: String, prompt: String): String {
        val key = apiKey.trim()
        val text = prompt.trim().take(4000)
        if (key.isEmpty() || text.isEmpty()) return ""
        return withContext(Dispatchers.IO) {
            runCatching {
                val request = Request.Builder()
                    .url(baseUrl.newBuilder().addPathSegments("chat/completions").build())
                    .header("Authorization", "Bearer $key")
                    .header("Accept", "application/json")
                    .openRouterAttribution()
                    .post(titleRequest(text).toString().toRequestBody("application/json".toMediaType()))
                    .build()
                http.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@runCatching ""
                    titleFromResponse(response.body?.string().orEmpty())
                }
            }.getOrDefault("")
        }
    }
}

/** The chat/completions body that asks for a title. */
internal fun titleRequest(prompt: String, model: String = TITLE_MODEL): JSONObject = JSONObject()
    .put("model", model)
    .put("stream", false)
    // Room for a little hidden reasoning; the title itself is a few words.
    .put("max_tokens", 300)
    .put("temperature", 0.3)
    .put("reasoning", JSONObject().put("effort", "low").put("exclude", true))
    .put("messages", JSONArray()
        .put(JSONObject().put("role", "system").put("content", TITLE_INSTRUCTIONS))
        .put(JSONObject().put("role", "user").put("content", "First message of the conversation:\n$prompt")))

/** The title in an OpenRouter chat/completions reply, cleaned, or "". */
internal fun titleFromResponse(body: String): String = runCatching {
    val message = JSONObject(body).optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
        ?: return@runCatching ""
    val content = when (val value = message.opt("content")) {
        is String -> value
        is JSONArray -> (0 until value.length()).joinToString("") { value.optJSONObject(it)?.optString("text").orEmpty() }
        else -> ""
    }
    cleanChatTitle(content)
}.getOrDefault("")

/** The model's reply as one clean line of at most [MAX_TITLE_LENGTH] characters, or "". */
internal fun cleanChatTitle(text: String): String {
    val line = text.replace(Regex("(?is)<think>.*?</think>"), "")
        .lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
    val title = line
        .replace(Regex("(?i)^(?:chat title|title)\\s*[:：-]\\s*"), "")
        .replace(Regex("^[\\s\"'`*#_“”‘’«»]+|[\\s\"'`*#_“”‘’«».,;:!?。]+$"), "")
        .replace(Regex("\\s+"), " ")
        .trim()
    if (title.length <= MAX_TITLE_LENGTH) return title
    val cut = title.take(MAX_TITLE_LENGTH)
    val space = cut.lastIndexOf(' ')
    return (if (space > 20) cut.take(space) else cut).trim()
}
