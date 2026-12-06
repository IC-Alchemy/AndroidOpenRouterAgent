package com.example.openrouteragent

/**
 * The facts a reply's summary header can show, in the order they are drawn. Settings store [key]s, so a stored list
 * that names an unknown or removed field simply drops out.
 */
internal enum class ReplyHeaderField(val key: String, val label: String) {
    Model("model", "Model"),
    Speed("speed", "Speed"),
    Cost("cost", "Cost"),
    TotalTokens("totalTokens", "Total tokens"),
    TokenSplit("tokenSplit", "Tokens in and out"),
    CachedTokens("cachedTokens", "Cached tokens"),
    ReasoningTokens("reasoningTokens", "Reasoning tokens"),
    ToolCalls("toolCalls", "Tool calls"),
    SandboxRuns("sandboxRuns", "Sandbox runs"),
    Sources("sources", "Sources"),
    Elapsed("elapsed", "Elapsed"),
    Context("context", "Context"),
    Step("step", "Step");

    companion object {
        fun fromKey(key: String): ReplyHeaderField? = entries.firstOrNull { it.key == key }
    }
}

/** Model, speed and cost: what a reader wants first, and all that fits on a phone without swiping. */
internal val DEFAULT_REPLY_HEADER_FIELDS = listOf(
    ReplyHeaderField.Model.key,
    ReplyHeaderField.Speed.key,
    ReplyHeaderField.Cost.key,
)

/** One fact of a summary header: what is drawn, and the fuller wording a screen reader reads instead. */
internal data class ReplyHeaderFact(val field: ReplyHeaderField, val text: String, val spoken: String)

/** "41s", or "1m 12s" once it passes a minute. */
internal fun formatDuration(millis: Long): String {
    val seconds = (millis / 1_000).coerceAtLeast(0)
    return if (seconds < 60) "${seconds}s" else "${seconds / 60}m ${seconds % 60}s"
}

/** "claude-3.7-sonnet" for "anthropic/claude-3.7-sonnet". */
internal fun modelShortName(model: String): String = model.substringAfterLast('/')

/** The facts of a saved reply, in drawing order. A field with nothing to report is left out. */
internal fun replyHeaderFacts(entry: ChatEntry): List<ReplyHeaderFact> = buildList {
    entry.modelUsed?.takeIf { it.isNotBlank() }?.let {
        add(ReplyHeaderFact(ReplyHeaderField.Model, modelShortName(it), "Model $it"))
    }
    entry.tokensPerSecond?.let {
        add(ReplyHeaderFact(ReplyHeaderField.Speed, formatRate(it), "Speed ${formatRate(it)}"))
    }
    val usage = entry.usage
    usage?.cost?.let { add(ReplyHeaderFact(ReplyHeaderField.Cost, formatCost(it), "Cost ${formatCost(it)}")) }
    usage?.let {
        add(ReplyHeaderFact(ReplyHeaderField.TotalTokens, "${it.totalTokens} tok",
            "${it.totalTokens} tokens total"))
        add(ReplyHeaderFact(ReplyHeaderField.TokenSplit, "${it.inputTokens} in / ${it.outputTokens} out",
            "${it.inputTokens} tokens in, ${it.outputTokens} tokens out"))
        if (it.cachedTokens > 0) add(ReplyHeaderFact(ReplyHeaderField.CachedTokens, "${it.cachedTokens} cached",
            "${it.cachedTokens} cached tokens"))
        if (it.reasoningTokens > 0) add(ReplyHeaderFact(ReplyHeaderField.ReasoningTokens,
            "${it.reasoningTokens} reasoning", "${it.reasoningTokens} reasoning tokens"))
    }
    if (entry.toolActivity.isNotEmpty()) add(countFact(ReplyHeaderField.ToolCalls, entry.toolActivity.size, "tool call"))
    if (entry.shellSteps.isNotEmpty()) add(countFact(ReplyHeaderField.SandboxRuns, entry.shellSteps.size, "sandbox run"))
    if (entry.citations.isNotEmpty()) add(countFact(ReplyHeaderField.Sources, entry.citations.size, "source"))
    entry.durationMillis?.takeIf { it > 0 }?.let {
        add(ReplyHeaderFact(ReplyHeaderField.Elapsed, formatDuration(it), "Elapsed ${formatDuration(it)}"))
    }
    entry.contextPercent?.let { add(ReplyHeaderFact(ReplyHeaderField.Context, "ctx $it%", "Context $it percent full")) }
    entry.step?.takeIf { it > 1 }?.let { add(ReplyHeaderFact(ReplyHeaderField.Step, "step $it", "Step $it")) }
}

/**
 * The facts of a running reply. Speed reads the live rate of the call that is streaming, so it moves while the model
 * writes; the rest come from what the provider has reported so far.
 */
internal fun liveReplyHeaderFacts(progress: AgentProgress, now: Long): List<ReplyHeaderFact> = buildList {
    progress.model?.takeIf { it.isNotBlank() }?.let {
        add(ReplyHeaderFact(ReplyHeaderField.Model, modelShortName(it), "Model $it"))
    }
    progress.rate.tokensPerSecond?.let {
        add(ReplyHeaderFact(ReplyHeaderField.Speed, formatRate(it), "Speed ${formatRate(it)}"))
    }
    val usage = progress.usage
    usage?.cost?.let { add(ReplyHeaderFact(ReplyHeaderField.Cost, formatCost(it), "Cost ${formatCost(it)}")) }
    val rate = progress.rate
    if (rate.totalTokens > 0) {
        val total = (if (rate.estimated) "~" else "") + compactCount(rate.totalTokens) + " tok"
        add(ReplyHeaderFact(ReplyHeaderField.TotalTokens, total,
            "${if (rate.estimated) "about " else ""}${rate.totalTokens} tokens total"))
    }
    usage?.let {
        add(ReplyHeaderFact(ReplyHeaderField.TokenSplit, "${it.inputTokens} in / ${it.outputTokens} out",
            "${it.inputTokens} tokens in, ${it.outputTokens} tokens out"))
        if (it.cachedTokens > 0) add(ReplyHeaderFact(ReplyHeaderField.CachedTokens, "${it.cachedTokens} cached",
            "${it.cachedTokens} cached tokens"))
        if (it.reasoningTokens > 0) add(ReplyHeaderFact(ReplyHeaderField.ReasoningTokens,
            "${it.reasoningTokens} reasoning", "${it.reasoningTokens} reasoning tokens"))
    }
    if (progress.tools.isNotEmpty()) add(countFact(ReplyHeaderField.ToolCalls, progress.tools.size, "tool call"))
    val sandboxRuns = progress.files.size
    if (sandboxRuns > 0) add(countFact(ReplyHeaderField.SandboxRuns, sandboxRuns, "sandbox run"))
    if (progress.sources.isNotEmpty()) add(countFact(ReplyHeaderField.Sources, progress.sources.size, "source"))
    (now - progress.started).takeIf { it > 0 }?.let {
        add(ReplyHeaderFact(ReplyHeaderField.Elapsed, formatDuration(it), "Elapsed ${formatDuration(it)}"))
    }
    progress.context?.let {
        add(ReplyHeaderFact(ReplyHeaderField.Context, "ctx ${it.percent}%", "Context ${it.percent} percent full"))
    }
    progress.step.takeIf { it > 1 }?.let { add(ReplyHeaderFact(ReplyHeaderField.Step, "step $it", "Step $it")) }
}

/** The facts the user chose, in drawing order. Unknown keys are ignored, so an old setting cannot break the header. */
internal fun List<ReplyHeaderFact>.selectedFields(keys: List<String>): List<ReplyHeaderFact> {
    val chosen = keys.mapNotNull(ReplyHeaderField::fromKey).toSet()
    return filter { it.field in chosen }
}

/** The header as one sentence for a screen reader. */
internal fun List<ReplyHeaderFact>.spokenSummary(): String = joinToString(", ") { it.spoken }

private fun countFact(field: ReplyHeaderField, count: Int, noun: String): ReplyHeaderFact {
    val text = "$count $noun" + if (count == 1) "" else "s"
    return ReplyHeaderFact(field, text, text)
}
