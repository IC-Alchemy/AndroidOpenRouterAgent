package com.example.openrouteragent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/*
 * Conversation mode: two models take turns talking about a topic the user sets. Each side keeps its own history, so a
 * side sees its own replies and the other side's prompts: the user's topic opens the conversation, and after that
 * every prompt is the other side's last reply. A run ends at the turn limit, at the time limit, when the user stops
 * it, when a reply is hidden by the content policy, or on an error. Nothing here reaches the chat library.
 *
 * A turn is a plain Chat Completions call without tools, like the side conversation, so OpenRouter models, OpenAI
 * (direct) models and saved providers can all take part. This is the Android port of the desktop app's Conversation
 * Mode; where the desktop forks a separate process, Android uses its own coroutine and HTTP client.
 */

/** Most seconds a conversation may run. Matches the desktop app, and fits an Int of milliseconds. */
internal const val MAX_CONVERSATION_SECONDS = Int.MAX_VALUE / 1000

/** How long a side rests before the other side's turn, so a run stays readable as it happens. */
internal const val CONVERSATION_HANDOFF_MILLIS = 1_000L

/** Most characters kept from one reply, so a runaway model can't fill memory. */
private const val MAX_TURN_CHARS = 200_000

/**
 * The longest a single turn may run when no time limit is set. A run without a time limit would otherwise pass
 * [Long.MAX_VALUE] to a timeout, whose deadline arithmetic overflows and fires at once.
 */
private const val MAX_TURN_TIMEOUT_MS = 30L * 24 * 60 * 60 * 1_000

/** One side of a conversation: the model that speaks for it, and the perspective it argues from. */
internal data class ConversationSide(val modelId: String = "", val beliefs: String = "")

/** Where one side's turns are sent. */
internal data class ConversationTarget(
    /** The Chat Completions URL. */
    val url: String,
    val apiKey: String,
    /** The provider's own model ID, without any app prefix. */
    val model: String,
    /** The provider's name, for the transcript header and error messages. */
    val label: String,
    val openRouter: Boolean,
    /** OpenAI only reports usage on a stream when asked; the other providers report it unasked. */
    val includeUsageInStream: Boolean,
)

/** A checked conversation, ready to run. */
internal data class ConversationPlan(
    val targets: List<ConversationTarget>,
    val sides: List<ConversationSide>,
    val topic: String,
    val maxTurns: Int?,
    val maxSeconds: Int?,
)

/** The conversation can't run as set up. The message is ready to show. */
internal class ConversationSetupException(message: String) : IOException(message)

/** Why a run ended. */
internal enum class ConversationStop { Turns, Time, Stopped, Error, Moderated }

internal fun ConversationStop.label(): String = when (this) {
    ConversationStop.Turns -> "Turn limit reached"
    ConversationStop.Time -> "Time limit reached"
    ConversationStop.Stopped -> "Conversation stopped"
    ConversationStop.Error -> "Conversation ended"
    ConversationStop.Moderated -> "A reply was hidden by content policy"
}

/** One reply in the transcript. */
internal data class ConversationTurn(
    val side: Int,
    /** 1 for the first reply, in the order they were given. */
    val turn: Int,
    val text: String,
    val model: String?,
    val usage: TokenUsage? = null,
    /** A note under the reply, such as a run that stopped before it finished. */
    val notice: String? = null,
)

/** What a run reports as it goes. */
internal sealed interface ConversationEvent {
    /** The side is about to be asked, and nothing has come back yet. */
    data class Waiting(val side: Int) : ConversationEvent
    /** The side's reply so far. Only sent when no content check is on. */
    data class Live(val side: Int, val text: String) : ConversationEvent
    /** A finished reply. */
    data class Replied(val side: Int, val text: String, val model: String?, val usage: TokenUsage?) :
        ConversationEvent
    /** The reply is on its way to the other side, which goes next. */
    data class Handoff(val side: Int) : ConversationEvent
    /** The run ended. [error] is set when it ended badly. */
    data class Done(val stop: ConversationStop, val error: String?) : ConversationEvent
}

/** Does one turn: sends [prompt] to a side, with that side's own history behind it, and returns its reply. */
internal typealias ConversationReply = suspend (
    target: ConversationTarget,
    systemPrompt: String,
    history: List<SideTextMessage>,
    prompt: String,
    onText: (String) -> Unit,
) -> SideReply

/**
 * The reason a side can't run as picked, or null when it can. A side with no model yet reports nothing, because the
 * model button already asks for one.
 */
internal fun conversationSideError(config: AgentConfig, modelId: String): String? {
    val id = modelId.trim()
    if (id.isEmpty()) return null
    if (isOpenAiModel(id)) {
        return if (config.openAiKey.isBlank()) "Add your OpenAI API key in Settings first." else null
    }
    val custom = customModelParts(id)
    if (custom == null) {
        return if (config.apiKey.isBlank()) "Add your OpenRouter API key in Settings first." else null
    }
    val provider = config.modelProviders.firstOrNull { it.id == custom.first }
        ?: return "Add this provider again in Settings."
    if (provider.apiKey.isBlank()) return "Add your ${provider.name} API key in Settings first."
    return provider.settingsError()
}

/** The reason a typed turn limit can't be used, or null when it is fine or still empty. */
internal fun turnLimitError(text: String): String? {
    val typed = text.trim()
    if (typed.isEmpty()) return null
    val value = typed.toIntOrNull()
    return if (value == null || value < 1) "The turn limit must be a positive whole number." else null
}

/** The reason a typed time limit can't be used, or null when it is fine or still empty. */
internal fun secondsLimitError(text: String): String? {
    val typed = text.trim()
    if (typed.isEmpty()) return null
    val value = typed.toIntOrNull()
    return if (value == null || value < 1 || value > MAX_CONVERSATION_SECONDS)
        "Enter a time limit from 1 to $MAX_CONVERSATION_SECONDS seconds." else null
}

/**
 * Where a side's turns go, from its model ID: the model's own provider (OpenRouter, OpenAI (direct) or a saved provider)
 * with that provider's key. The side conversation, chat titles, mini apps and creating with AI use it too, so every plain
 * chat call follows the selected model's provider. [openRouterUrl] is OpenRouter's Chat Completions URL.
 */
internal fun conversationTarget(
    config: AgentConfig,
    modelId: String,
    openRouterUrl: String = SIDE_OPENROUTER_URL,
): ConversationTarget {
    val id = modelId.trim()
    conversationSideError(config, id)?.let { throw ConversationSetupException(it) }
    if (isOpenAiModel(id)) {
        return ConversationTarget(SIDE_OPENAI_URL, config.openAiKey.trim(), openAiModelId(id), "OpenAI",
            openRouter = false, includeUsageInStream = true)
    }
    val custom = customModelParts(id)
    if (custom != null) {
        val provider = config.modelProviders.first { it.id == custom.first }
        val base = normalizeBaseUrl(provider.baseUrl) ?: provider.baseUrl.trimEnd('/')
        return ConversationTarget("$base/chat/completions", provider.apiKey.trim(), custom.second, provider.name,
            openRouter = false, includeUsageInStream = false)
    }
    return ConversationTarget(openRouterUrl, config.apiKey.trim(), id, "OpenRouter",
        openRouter = true, includeUsageInStream = false)
}

/**
 * Checks the setup and resolves both sides. Turn limits come first, so an entry that can't be used is reported before
 * a run starts rather than part way through one.
 */
internal fun planConversation(
    config: AgentConfig,
    sides: List<ConversationSide>,
    topic: String,
    maxTurnsText: String,
    maxSecondsText: String,
): ConversationPlan {
    if (sides.size != 2 || sides.any { it.modelId.isBlank() }) throw ConversationSetupException("Choose a model for each side.")
    sides.forEach { conversationSideError(config, it.modelId)?.let { message -> throw ConversationSetupException(message) } }
    turnLimitError(maxTurnsText)?.let { throw ConversationSetupException(it) }
    secondsLimitError(maxSecondsText)?.let { throw ConversationSetupException(it) }
    val maxTurns = maxTurnsText.trim().toIntOrNull()?.takeIf { it >= 1 }
    val maxSeconds = maxSecondsText.trim().toIntOrNull()?.takeIf { it in 1..MAX_CONVERSATION_SECONDS }
    if (maxTurns == null && maxSeconds == null) throw ConversationSetupException("Set a turn or time limit.")
    val text = topic.trim()
    if (text.isEmpty()) throw ConversationSetupException("Enter a conversation topic.")
    return ConversationPlan(sides.map { conversationTarget(config, it.modelId) }, sides, text, maxTurns, maxSeconds)
}

/** The system message for one side: what this conversation is, and the perspective the side argues from. */
internal fun conversationSystemPrompt(side: Int, sides: Int, beliefs: String): String {
    val base = "This is Conversation mode in OpenRouter Agent Studio: $sides AI models take turns discussing a topic " +
        "the user set. You are LLM ${side + 1}. Every message you receive is the other model's latest reply, or the " +
        "user's opening topic. Reply with what you want to say next, in a few short paragraphs at most, and move the " +
        "discussion on. Don't write the other model's turn, and don't label your reply with your own name."
    val extra = beliefs.trim()
    return if (extra.isEmpty()) base else "$base\n\nThe perspective you argue from:\n$extra"
}

/**
 * The Chat Completions body for one turn: the side's system message, the turns it has already taken, then [prompt] —
 * the user's topic on the opening turn, and the other side's last reply after that.
 */
internal fun conversationRequestBody(
    target: ConversationTarget,
    systemPrompt: String,
    history: List<SideTextMessage>,
    prompt: String,
): JSONObject {
    val messages = JSONArray().put(JSONObject().put("role", "system").put("content", systemPrompt))
    history.filter { it.text.isNotBlank() }.forEach {
        messages.put(JSONObject().put("role", if (it.fromUser) "user" else "assistant").put("content", it.text))
    }
    messages.put(JSONObject().put("role", "user").put("content", prompt))
    val body = JSONObject().put("model", target.model).put("stream", true).put("messages", messages)
    if (target.includeUsageInStream) body.put("stream_options", JSONObject().put("include_usage", true))
    return body
}

/** Sends one conversation turn. Its requests are separate from the main chat's, so a run can go on beside them. */
internal class ConversationClient(private val http: OkHttpClient = chatHttpClient()) {
    suspend fun reply(
        target: ConversationTarget,
        systemPrompt: String,
        history: List<SideTextMessage>,
        prompt: String,
        onText: (String) -> Unit,
    ): SideReply {
        val key = target.apiKey.trim()
        require(key.isNotEmpty()) { "Add your ${target.label} API key in Settings first." }
        val builder = Request.Builder().url(target.url)
            .header("Authorization", "Bearer $key")
            .header("Accept", "text/event-stream")
        if (target.openRouter) builder.openRouterAttribution()
        val request = builder
            .post(conversationRequestBody(target, systemPrompt, history, prompt).toString()
                .toRequestBody("application/json".toMediaType()))
            .build()
        return streamChatCompletion(http, request, target.label, key, onText)
    }
}

/**
 * Runs the conversation, one side at a time, until a limit stops it. [reply] does a single turn, [clock] is monotonic
 * so the elapsed time and the time limit survive a wall-clock change, and [moderate] checks a reply before it is shown
 * (null turns the check off).
 *
 * The time limit is applied to the turn in flight as well as between turns, so a slow model can't run past it.
 */
internal suspend fun runConversation(
    plan: ConversationPlan,
    reply: ConversationReply,
    clock: () -> Long,
    onEvent: (ConversationEvent) -> Unit,
    handoffMillis: Long = CONVERSATION_HANDOFF_MILLIS,
    moderate: (suspend (String) -> Boolean)? = null,
) {
    val startedAt = clock()
    val limitMs = plan.maxSeconds?.let { it * 1000L } ?: Long.MAX_VALUE
    val sides = plan.targets.size
    val histories = List(sides) { mutableListOf<SideTextMessage>() }
    var turn = 0
    var prompt = plan.topic
    var stop: ConversationStop? = null
    var error: String? = null
    try {
        while (true) {
            val remaining = limitMs - (clock() - startedAt)
            if (remaining <= 0) {
                stop = ConversationStop.Time
                break
            }
            val side = turn % sides
            onEvent(ConversationEvent.Waiting(side))
            val answer = try {
                withTimeout(remaining.coerceAtMost(MAX_TURN_TIMEOUT_MS)) {
                    val system = conversationSystemPrompt(side, sides, plan.sides[side].beliefs)
                    reply(plan.targets[side], system, histories[side], prompt) { partial ->
                        // A reply streams to the screen only when nothing has to check it first.
                        if (moderate == null) onEvent(ConversationEvent.Live(side, partial.take(MAX_TURN_CHARS)))
                    }
                }
            } catch (timedOut: TimeoutCancellationException) {
                stop = ConversationStop.Time
                break
            }
            val text = answer.text.take(MAX_TURN_CHARS)
            if (moderate != null && !moderate(text)) {
                stop = ConversationStop.Moderated
                break
            }
            histories[side] += SideTextMessage(fromUser = true, text = prompt)
            histories[side] += SideTextMessage(fromUser = false, text = text)
            ++turn
            onEvent(ConversationEvent.Replied(side, text, answer.model, answer.usage))
            if (turn == plan.maxTurns) {
                stop = ConversationStop.Turns
                break
            }
            prompt = text
            onEvent(ConversationEvent.Handoff(turn % sides))
            if (handoffMillis > 0) delay(handoffMillis)
        }
    } catch (canceled: CancellationException) {
        stop = stop ?: ConversationStop.Stopped
        throw canceled
    } catch (failure: Exception) {
        stop = ConversationStop.Error
        error = plan.targets.map { it.apiKey }.filter(String::isNotBlank)
            .fold(failure.message ?: "The model request failed.") { message, key -> message.withoutKey(key) }
    } finally {
        onEvent(ConversationEvent.Done(stop ?: ConversationStop.Stopped, error))
    }
}
