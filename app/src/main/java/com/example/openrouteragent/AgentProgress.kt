package com.example.openrouteragent

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

private const val MAX_LIVE_TEXT = 96_000
private const val MAX_SUMMARY = 48_000
private const val MAX_BLOCK_TEXT = 24_000
private const val MAX_BLOCKS = 80

internal data class LiveTool(val id: String, val name: String, val status: String, val detail: String?)
internal data class LiveFile(val containerId: String, val file: ContainerFileRef)

/** One entry of the live run timeline, in the order the model produced it. */
internal sealed interface LiveBlock {
    data class Thinking(val text: String) : LiveBlock
    data class Answer(val text: String) : LiveBlock
    data class ToolCall(val id: String) : LiveBlock
}

internal sealed interface RunUpdate {
    data object Pulse : RunUpdate
    data class Phase(val phase: String, val detail: String?, val step: Int?) : RunUpdate
    data class Text(val text: String, val summary: Boolean) : RunUpdate
    data class Tool(val entry: LiveTool) : RunUpdate
    data class Usage(val value: TokenUsage) : RunUpdate
    data class Context(val value: ContextSnapshot) : RunUpdate
    data class Source(val value: WebCitation) : RunUpdate
    data class Files(val value: List<LiveFile>) : RunUpdate
}

internal data class AgentProgress(
    val started: Long,
    val lastEvent: Long = started,
    val phase: String = "starting",
    val detail: String? = null,
    val step: Int = 1,
    val model: String? = null,
    val answer: String = "",
    val summary: String = "",
    val tools: List<LiveTool> = emptyList(),
    val sources: List<WebCitation> = emptyList(),
    val files: List<LiveFile> = emptyList(),
    val usage: TokenUsage? = null,
    val timeline: List<LiveBlock> = emptyList(),
    /** How many blocks were trimmed from the start of the timeline, so each block keeps a stable position key. */
    val timelineOffset: Int = 0,
    /** Characters of reply and reasoning streamed so far, for a live token estimate before usage arrives. */
    val streamedChars: Long = 0,
    /** When the first reply or reasoning text arrived. */
    val firstOutputAt: Long? = null,
    val lastOutputAt: Long? = null,
    /** Time spent streaming text. Gaps longer than [STREAM_GAP_MS], such as tool runs, are left out. */
    val streamingMillis: Long = 0,
    /** Tokens per second and tokens so far, per model call and for the whole run. */
    val rate: TokenRate = TokenRate(),
    val revision: Int = 0,
    val context: ContextSnapshot? = null,
) {
    /** Output tokens so far: the reported count when the provider sent one, else an estimate. */
    val outputTokens: Int get() = maxOf(usage?.outputTokens ?: 0, (streamedChars / 4).toInt())

    /** Estimated tokens per second while text was streaming, or null before there is enough to measure. */
    fun tokensPerSecond(): Double? {
        if (streamingMillis < 1_000 || streamedChars == 0L) return null
        return streamedChars / 4.0 / (streamingMillis / 1000.0)
    }

    fun tool(id: String): LiveTool? = tools.lastOrNull { it.id == id }

    fun apply(updates: List<RunUpdate>, now: Long): AgentProgress {
        if (updates.isEmpty()) return this
        var result = this
        for (update in updates) {
            result = when (update) {
                RunUpdate.Pulse -> result
                is RunUpdate.Phase -> result.copy(rate = result.rate.phase(update.phase, update.detail, now),
                    phase = update.phase, detail = update.detail,
                    step = update.step ?: result.step,
                    model = if (update.phase == "waiting") update.detail ?: result.model else result.model)
                is RunUpdate.Text -> {
                    val gap = result.lastOutputAt?.let { now - it }?.takeIf { it in 0..STREAM_GAP_MS } ?: 0
                    val streamed = result.copy(streamedChars = result.streamedChars + update.text.length,
                        firstOutputAt = result.firstOutputAt ?: now, lastOutputAt = now,
                        streamingMillis = result.streamingMillis + gap,
                        rate = result.rate.text(update.text.length, now)).withTimeline(result.timeline.append(update))
                    if (update.summary) {
                        streamed.copy(summary = (result.summary + update.text).takeLast(MAX_SUMMARY), phase = "reasoning")
                    } else {
                        streamed.copy(answer = (result.answer + update.text).takeLast(MAX_LIVE_TEXT), phase = "answering")
                    }
                }
                is RunUpdate.Tool -> {
                    val next = update.entry
                    val index = result.tools.indexOfFirst { it.id == next.id }
                    val tools = if (index < 0) (result.tools + next).takeLast(MAX_BLOCKS)
                        else result.tools.toMutableList().apply { set(index, next) }
                    // Only a new tool gets a block. An update to a tool whose block was trimmed stays out of order.
                    if (index < 0) result.copy(tools = tools).withTimeline(result.timeline + LiveBlock.ToolCall(next.id))
                    else result.copy(tools = tools)
                }
                is RunUpdate.Context -> result.copy(context = update.value)
                is RunUpdate.Usage -> result.copy(usage = update.value,
                    rate = result.rate.usage(update.value.outputTokens, update.value.totalTokens, now))
                is RunUpdate.Source -> result.copy(sources = (result.sources + update.value).distinctBy { it.url }.take(32))
                is RunUpdate.Files -> result.copy(files = (result.files + update.value)
                    .distinctBy { it.containerId to it.file.fileId }.takeLast(48))
            }
        }
        return result.copy(lastEvent = now, revision = revision + 1)
    }
}

private const val STREAM_GAP_MS = RATE_STREAM_GAP_MS

private val runningToolStates = setOf("preparing", "in_progress", "searching", "running", "running in background",
    "generating", "awaiting approval")

/** The run is being continued in a fresh request; tools that were still running when it stopped are marked so. */
internal fun AgentProgress.continuing(attempt: Int, limit: Int): AgentProgress = stopped().copy(
    phase = "continuing", detail = "$attempt of $limit", revision = revision + 1)

/** A reply reached the output token limit and the app is asking the model to write the rest of it. */
internal fun AgentProgress.extending(attempt: Int, limit: Int): AgentProgress =
    copy(phase = "extending", detail = "$attempt of $limit", revision = revision + 1)

/** The progress of a run that ended early: tools still marked as running are shown as stopped. */
internal fun AgentProgress.stopped(): AgentProgress =
    copy(tools = tools.map { if (it.status in runningToolStates) it.copy(status = "stopped") else it })

/** Rebuilds what a stopped reply showed from its saved turn, for when the chat is opened again. */
internal fun stoppedProgress(turn: InterruptedTurn, now: Long): AgentProgress {
    val tools = turn.toolActivity.mapIndexed { index, tool -> LiveTool("saved-$index", tool.name, tool.status, tool.detail) }
    val timeline = buildList<LiveBlock> {
        if (turn.reasoningSummary.isNotBlank()) add(LiveBlock.Thinking(turn.reasoningSummary.takeLast(MAX_BLOCK_TEXT)))
        tools.forEach { add(LiveBlock.ToolCall(it.id)) }
        if (turn.reply.isNotBlank()) add(LiveBlock.Answer(turn.reply.takeLast(MAX_BLOCK_TEXT)))
    }
    val dropped = (timeline.size - MAX_BLOCKS).coerceAtLeast(0)
    return AgentProgress(now, answer = turn.reply, summary = turn.reasoningSummary, tools = tools.takeLast(MAX_BLOCKS),
        sources = turn.citations, usage = turn.usage, timeline = timeline.drop(dropped), timelineOffset = dropped).stopped()
}

private fun AgentProgress.withTimeline(next: List<LiveBlock>): AgentProgress {
    val dropped = (next.size - MAX_BLOCKS).coerceAtLeast(0)
    return copy(timeline = next.drop(dropped), timelineOffset = timelineOffset + dropped)
}

private fun List<LiveBlock>.append(update: RunUpdate.Text): List<LiveBlock> {
    if (update.text.isEmpty()) return this
    val last = lastOrNull()
    return when {
        update.summary && last is LiveBlock.Thinking ->
            dropLast(1) + LiveBlock.Thinking((last.text + update.text).takeLast(MAX_BLOCK_TEXT))
        !update.summary && last is LiveBlock.Answer ->
            dropLast(1) + LiveBlock.Answer((last.text + update.text).takeLast(MAX_BLOCK_TEXT))
        else -> {
            // The runtime separates parts with blank lines. A new block does not need them.
            val text = update.text.trimStart('\n')
            if (text.isEmpty()) this
            else this + if (update.summary) LiveBlock.Thinking(text) else LiveBlock.Answer(text)
        }
    }
}

internal fun parseRunUpdates(events: JSONArray): List<RunUpdate> = buildList {
    for (index in 0 until events.length().coerceAtMost(80)) {
        val event = events.optJSONObject(index) ?: continue
        when (event.optString("kind")) {
            "pulse" -> add(RunUpdate.Pulse)
            "phase" -> add(RunUpdate.Phase(event.optString("phase"), event.string("detail"),
                event.optInt("step").takeIf { it > 0 }))
            "text", "reasoning" -> add(RunUpdate.Text(event.optString("text"), event.optString("kind") == "reasoning"))
            "tool" -> add(RunUpdate.Tool(LiveTool(event.getString("id"), event.getString("name"),
                event.getString("status"), event.string("detail"))))
            "usage" -> {
                val input = event.optInt("inputTokens")
                val output = event.optInt("outputTokens")
                add(RunUpdate.Usage(TokenUsage(input, output, input + output,
                    event.optDouble("cost").takeIf { it.isFinite() }, event.optInt("cachedTokens"),
                    event.optInt("reasoningTokens"))))
            }
            "source" -> {
                val url = event.string("url")?.takeIf { it.toHttpUrlOrNull() != null } ?: continue
                add(RunUpdate.Source(WebCitation(event.string("title") ?: url, url)))
            }
            "files" -> {
                val container = event.string("containerId") ?: continue
                val files = event.optJSONArray("files") ?: continue
                val parsed = (0 until files.length().coerceAtMost(48)).mapNotNull {
                    val file = files.optJSONObject(it) ?: return@mapNotNull null
                    val id = file.string("id") ?: return@mapNotNull null
                    val name = file.string("name") ?: return@mapNotNull null
                    LiveFile(container, ContainerFileRef(id, name))
                }
                add(RunUpdate.Files(parsed))
            }
        }
    }
}

private fun JSONObject.string(key: String): String? = (opt(key) as? String)?.takeIf { it.isNotBlank() }
