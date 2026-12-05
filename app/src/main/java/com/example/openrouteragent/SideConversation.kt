package com.example.openrouteragent

import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject

/*
 * Side conversation: a separate chat in a panel over the main chat. It has its own requests and history, so a main
 * chat run and a side request never wait for or cancel each other. With "Include main chat context" on, each side
 * request carries a read-only copy of the main chat; nothing from the side conversation is written to the main chat.
 *
 * Side requests are plain Chat Completions calls without tools, streamed to the selected model's provider: OpenRouter
 * with the OpenRouter key, api.openai.com with the OpenAI key for "openai-direct/" models, or a saved provider's base
 * URL with that provider's key for "custom/" models. Each key only goes to its own host.
 */

internal const val SIDE_OPENROUTER_URL = "https://openrouter.ai/api/v1/chat/completions"
internal const val SIDE_OPENAI_URL = "https://api.openai.com/v1/chat/completions"

/** Most characters of main chat sent as context, newest messages first; older messages are left out. */
internal const val SIDE_CONTEXT_MAX_CHARS = 60_000
/** Most characters of one main chat message sent as context. Longer messages keep their start and end. */
internal const val SIDE_CONTEXT_MAX_MESSAGE_CHARS = 12_000

internal const val SIDE_SYSTEM_PROMPT = "This is a side conversation in OpenRouter Agent Studio. The user opened it " +
    "next to their main chat to ask something separately; the main chat keeps going on its own and nothing said here " +
    "is added to it. Answer the user's side messages directly."

/** One message of a conversation as plain text, for building side requests. */
internal data class SideTextMessage(val fromUser: Boolean, val text: String)

/** The main chat as context: the text to send, and how many messages it holds or leaves out. */
internal data class MainChatContext(val text: String, val included: Int, val omitted: Int)

/**
 * The main chat written out as a transcript, newest messages kept first when it is too long. [pendingPrompt] is a
 * main chat message still waiting for its reply. Returns null when there is nothing to share.
 */
internal fun mainChatContext(
    messages: List<SideTextMessage>,
    pendingPrompt: String? = null,
    maxChars: Int = SIDE_CONTEXT_MAX_CHARS,
    maxMessageChars: Int = SIDE_CONTEXT_MAX_MESSAGE_CHARS,
): MainChatContext? {
    val blocks = messages.mapNotNull { message ->
        val text = message.text.trim().takeIf(String::isNotEmpty) ?: return@mapNotNull null
        "${if (message.fromUser) "User" else "Assistant"}: ${clipMiddle(text, maxMessageChars)}"
    } + listOfNotNull(pendingPrompt?.trim()?.takeIf(String::isNotEmpty)?.let {
        "User (still waiting for the main chat's reply): ${clipMiddle(it, maxMessageChars)}"
    })
    if (blocks.isEmpty()) return null
    val kept = ArrayDeque<String>()
    var used = 0
    for (block in blocks.asReversed()) {
        val cost = block.length + 2
        if (kept.isNotEmpty() && used + cost > maxChars) break
        kept.addFirst(if (cost > maxChars) clipMiddle(block, maxChars - 2) else block)
        used += cost
    }
    val omitted = blocks.size - kept.size
    val transcript = buildString {
        if (omitted > 0) append("[").append(omitted).append(" earlier main chat messages left out]\n\n")
        append(kept.joinToString("\n\n"))
    }
    return MainChatContext(transcript, kept.size, omitted)
}

/** The system message: what the side conversation is and, when given, the main chat as read-only context. */
internal fun sideSystemPrompt(context: MainChatContext?): String = if (context == null) SIDE_SYSTEM_PROMPT else
    SIDE_SYSTEM_PROMPT + "\n\nFor context, here is the user's main chat so far. It is read-only reference: the " +
        "main chat continues separately, so don't reply to it or carry on its tasks unless the user asks you to " +
        "here.\n\n<main_chat>\n" + context.text + "\n</main_chat>"

/** Where a side request goes. [model] is the provider's own model ID. */
internal data class SideTarget(
    val url: String,
    val apiKey: String,
    val model: String,
    val openRouter: Boolean,
    /** The provider's name, for error messages. */
    val label: String = if (openRouter) "OpenRouter" else "OpenAI",
    /** OpenAI only reports usage on a stream when asked; OpenRouter and saved providers are not asked. */
    val includeUsageInStream: Boolean = !openRouter,
) {
    override fun toString() = "SideTarget($label, $url, $model)"

    companion object {
        fun openRouter(apiKey: String, model: String) = SideTarget(SIDE_OPENROUTER_URL, apiKey, model, openRouter = true)
        fun openAi(apiKey: String, model: String) = SideTarget(SIDE_OPENAI_URL, apiKey, model, openRouter = false)
        /** The provider [conversationTarget] resolved for the selected model. */
        fun from(target: ConversationTarget) = SideTarget(target.url, target.apiKey, target.model, target.openRouter,
            target.label, target.includeUsageInStream)
    }
}

/** The Chat Completions body for a side request: the system message, then the side conversation so far. */
internal fun sideRequestBody(target: SideTarget, history: List<SideTextMessage>, context: MainChatContext?): JSONObject {
    val messages = JSONArray().put(JSONObject().put("role", "system").put("content", sideSystemPrompt(context)))
    history.filter { it.text.isNotBlank() }.forEach {
        messages.put(JSONObject().put("role", if (it.fromUser) "user" else "assistant").put("content", it.text))
    }
    val body = JSONObject().put("model", target.model).put("stream", true).put("messages", messages)
    // OpenAI only adds usage to a stream when asked; OpenRouter always sends it in the last chunk.
    if (target.includeUsageInStream) body.put("stream_options", JSONObject().put("include_usage", true))
    return body
}

/** Sends side requests. It shares nothing with the agent runtime, so it runs alongside a main chat run. */
internal class SideConversationClient(
    private val http: OkHttpClient = chatHttpClient(),
) {
    /** Streams one reply. Cancelling the calling coroutine cancels the HTTP call. */
    suspend fun stream(
        target: SideTarget,
        history: List<SideTextMessage>,
        context: MainChatContext?,
        onText: (String) -> Unit,
    ): SideReply {
        val provider = target.label
        val key = target.apiKey.trim()
        require(key.isNotEmpty()) { "Add your $provider API key in Settings first." }
        val request = plainChatRequest(target.url, key, target.openRouter,
            sideRequestBody(target, history, context), "text/event-stream")
        return streamChatCompletion(http, request, provider, key, onText)
    }
}

private fun clipMiddle(text: String, max: Int): String {
    if (text.length <= max) return text
    val marker = "\n[…]\n"
    val keep = (max - marker.length).coerceAtLeast(2)
    return text.take(keep / 2) + marker + text.takeLast(keep - keep / 2)
}
