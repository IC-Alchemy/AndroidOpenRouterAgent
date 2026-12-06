package com.example.openrouteragent

import org.json.JSONObject
import kotlin.math.ceil

/** The summary reserve and in-flight buffer are deliberately independent. */
data class ContextBudget(
    val modelWindow: Int,
    val maxOutputTokens: Int,
    val summaryReserve: Int = 20_000,
    val turnBuffer: Int = 13_000,
) {
    init {
        require(modelWindow > 0 && maxOutputTokens > 0 && summaryReserve >= 0 && turnBuffer >= 0)
    }
    val reserve get() = minOf(maxOutputTokens, summaryReserve)
    val effectiveWindow get() = modelWindow - reserve
    val usable get() = (effectiveWindow - turnBuffer).coerceAtLeast(0)
    val warnAt get() = (usable * 0.80).toInt()
    val compactAt get() = (usable * 0.90).toInt()

    companion object {
        const val FALLBACK_WINDOW = 128_000
        fun forModel(window: Int?, output: Int?) = ContextBudget(
            window?.takeIf { it > 0 } ?: FALLBACK_WINDOW,
            output?.takeIf { it > 0 } ?: 20_000,
        )
    }
}

@kotlinx.serialization.Serializable
enum class StopClass {
    OUTPUT_CAP_REASONING, OUTPUT_CAP_CUT, CONTEXT_OVERFLOW, OTHER;

    val explanation: String? get() = when (this) {
        OUTPUT_CAP_REASONING -> "Reasoning ate the output budget. Lower reasoning effort or raise the output limit."
        OUTPUT_CAP_CUT -> "The answer was cut (max output tokens). Continue from where it stopped."
        CONTEXT_OVERFLOW -> "The prompt exceeded the model's context window. Reduce the context or start a new chat with the saved work."
        OTHER -> null
    }
}

/** A provider's length finish reason is an output cap, not a context overflow.
 * Use per-response usage, never the sum of a multi-step agent run. */
internal fun classifyStop(
    usage: TokenUsage?, finishReason: String?, errorBody: String?,
    visibleTokens: Int? = null, promptTokens: Int? = null, modelWindow: Int? = null,
): StopClass {
    val reason = finishReason.orEmpty().trim().lowercase()
    val error = errorBody.orEmpty().lowercase()
    val outputLimit = reason in setOf("length", "max_output_tokens", "max_tokens", "max_completion_tokens")
    val contextError = listOf("context_length_exceeded", "context_window_exceeded",
        "maximum context length", "max context length", "context window exceeded", "maximum context window",
        "context length exceeded", "exceeds the context window", "exceeds the model's context",
        "prompt is too long", "input is too long", "conversation is too large",
        "prompt exceeded the model's context window").any(error::contains)
    if (contextError || (promptTokens != null && modelWindow != null && promptTokens > modelWindow))
        return StopClass.CONTEXT_OVERFLOW
    if (!outputLimit) return StopClass.OTHER
    if (usage != null && usage.outputTokens > 0 &&
        usage.reasoningTokens.toLong() * 10 >= usage.outputTokens.toLong() * 9 &&
        (visibleTokens ?: (usage.outputTokens - usage.reasoningTokens).coerceAtLeast(0)) < 200)
        return StopClass.OUTPUT_CAP_REASONING
    // Providers sometimes omit usage. A confirmed output cap with visible text is still a cut.
    return if (visibleTokens == null || visibleTokens > 0) StopClass.OUTPUT_CAP_CUT else StopClass.OTHER
}

/** Normalize Responses and Chat Completions usage without changing accounting semantics. */
internal fun readStopUsage(value: JSONObject?): TokenUsage? {
    if (value == null) return null
    val input = value.optInt("input_tokens", value.optInt("prompt_tokens"))
    val output = value.optInt("output_tokens", value.optInt("completion_tokens"))
    val details = value.optJSONObject("output_tokens_details") ?: value.optJSONObject("completion_tokens_details")
    val inputDetails = value.optJSONObject("input_tokens_details") ?: value.optJSONObject("prompt_tokens_details")
    return TokenUsage(input, output, value.optInt("total_tokens", input + output),
        value.optDouble("cost").takeIf { it.isFinite() },
        inputDetails?.optInt("cached_tokens", value.optInt("cached_tokens")) ?: value.optInt("cached_tokens"),
        details?.optInt("reasoning_tokens", value.optInt("reasoning_tokens")) ?: value.optInt("reasoning_tokens"))
}

/** The SDK's live usage event is cumulative. Recover the last actual model call. */
internal fun responseUsageDelta(previous: TokenUsage?, current: TokenUsage): TokenUsage =
    if (previous == null || current.inputTokens < previous.inputTokens ||
        current.outputTokens < previous.outputTokens) current
    else TokenUsage(current.inputTokens - previous.inputTokens, current.outputTokens - previous.outputTokens,
        (current.totalTokens - previous.totalTokens).coerceAtLeast(0),
        current.cost?.let { it - (previous.cost ?: 0.0) },
        (current.cachedTokens - previous.cachedTokens).coerceAtLeast(0),
        (current.reasoningTokens - previous.reasoningTokens).coerceAtLeast(0))

internal fun lowerReasoningEffort(effort: String): String? = when (effort.lowercase()) {
    "xhigh", "max" -> "high"
    "high" -> "medium"
    "medium" -> "low"
    "" -> "low"
    "low" -> "minimal"
    "minimal" -> "off"
    else -> null
}

/** This is an estimate, not a model tokenizer. Provider input usage replaces it when available. */
internal fun estimateTextTokens(text: String): Int = ceil(text.toByteArray(Charsets.UTF_8).size / 3.0).toInt()

internal data class ContextSnapshot(
    val budget: ContextBudget,
    val promptTokens: Int,
    val estimated: Boolean,
    val systemTokens: Int = 0,
    val toolTokens: Int = 0,
    val historyTokens: Int = 0,
    val lastOutputTokens: Int = 0,
    val estimatedWindow: Boolean = false,
) {
    val percent: Int get() = if (budget.usable == 0) 100 else
        (100L * promptTokens / budget.usable).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}

/** Inspect the serialized request immediately before transport, without modifying history or cache keys. */
internal fun measureContext(body: String, window: Int?, configuredOutput: Int?): ContextSnapshot {
    val root = JSONObject(body)
    val output = sequenceOf("max_output_tokens", "max_completion_tokens", "max_tokens")
        .map { root.optInt(it) }.firstOrNull { it > 0 } ?: configuredOutput
    val budget = ContextBudget.forModel(window, output)
    fun tokens(key: String): Int {
        val value = root.opt(key)?.takeUnless { it == JSONObject.NULL }?.toString() ?: return 0
        // Base64 is transport encoding, not language tokens. Reserve a conservative
        // estimate per inline image instead of counting every encoded byte as text.
        val image = Regex("data:image/[A-Za-z0-9.+-]+;base64,[A-Za-z0-9+/=]+")
        val matches = image.findAll(value).count()
        return estimateTextTokens(image.replace(value, "[inline image]")) + matches * 4096
    }
    val system = tokens("instructions")
    val tools = tokens("tools")
    val history = tokens("input") + tokens("messages")
    return ContextSnapshot(budget, system + tools + history, true, system, tools, history,
        estimatedWindow = window == null || window <= 0)
}
