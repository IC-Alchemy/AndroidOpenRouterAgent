package com.example.openrouteragent

import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Which half of the mode is on screen: the setup, or a conversation running or finished. */
internal enum class ConversationPhase { Setup, Live }

/**
 * Conversation mode's state. A run has its own coroutine and its own HTTP client, so a main chat run is never waited
 * for, blocked or cancelled, and the main chat's messages are never written to. Like the side conversation it lives as
 * long as the screen's view model and is not saved to the chat library; leaving the mode stops a run in progress, so
 * nothing keeps spending tokens off screen.
 */
internal class ConversationModeModel(
    private val scope: CoroutineScope,
    private val reply: ConversationReply = ConversationClient()::reply,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val handoffMillis: Long = CONVERSATION_HANDOFF_MILLIS,
) {
    var isOpen by mutableStateOf(false)
        private set
    var phase by mutableStateOf(ConversationPhase.Setup)
        private set
    /** The two sides, in speaking order. Always two, so the setup form keeps its shape while it is edited. */
    var sides by mutableStateOf(listOf(ConversationSide(), ConversationSide()))
        private set
    var topic by mutableStateOf("")
    var maxTurnsText by mutableStateOf("")
    var maxSecondsText by mutableStateOf("")
    var entries by mutableStateOf<List<ConversationTurn>>(emptyList())
        private set
    /** The reply arriving now. Empty while a content check is on, because a reply is only shown once it is checked. */
    var liveText by mutableStateOf("")
        private set
    /** The side answering now, or null. */
    var waitingSide by mutableStateOf<Int?>(null)
        private set
    /** The side that goes next, while the reply is passed across. */
    var handoffTo by mutableStateOf<Int?>(null)
        private set
    /** How the last run ended, or null before the first one. */
    var stop by mutableStateOf<ConversationStop?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var running by mutableStateOf(false)
        private set
    var elapsedMs by mutableLongStateOf(0L)
        private set
    /** The run in progress or last run, which is what its limits are shown from. */
    var plan by mutableStateOf<ConversationPlan?>(null)
        private set

    private var job: Job? = null
    private var startedAt = 0L
    /** Bumped by [start], so a run that was replaced can't write into the new one. */
    private var generation = 0

    /** Opens the mode, suggesting the model already chosen for the main chat on any side that has none yet. */
    fun open(suggestedModelId: String) {
        val suggestion = suggestedModelId.trim()
        if (suggestion.isNotEmpty()) {
            sides = sides.map { if (it.modelId.isBlank()) it.copy(modelId = suggestion) else it }
        }
        error = null
        isOpen = true
    }

    /** Leaves the mode, stopping a run in progress. The setup and the transcript are kept for the next time. */
    fun close() {
        stop()
        isOpen = false
    }

    fun showSetup() {
        phase = ConversationPhase.Setup
    }

    fun showConversation() {
        phase = ConversationPhase.Live
    }

    fun setModel(index: Int, modelId: String) = updateSide(index) { it.copy(modelId = modelId) }

    fun setBeliefs(index: Int, beliefs: String) = updateSide(index) { it.copy(beliefs = beliefs) }

    private fun updateSide(index: Int, change: (ConversationSide) -> ConversationSide) {
        sides = sides.mapIndexed { position, side -> if (position == index) change(side) else side }
    }

    fun clearError() {
        error = null
    }

    /**
     * Reads the clock again, so the elapsed time on screen stays live. The screen calls this once a second while a run
     * is going, rather than the run reporting every tick, so a fast model doesn't re-render the numbers constantly.
     */
    fun refreshElapsed() {
        if (running) elapsedMs = clock() - startedAt
    }

    /** Stops the run. Replies already given are kept. */
    fun stop() {
        job?.cancel()
    }

    /** The reason the conversation can't start as set up, or null when it can. */
    fun setupError(config: AgentConfig): String? = try {
        planConversation(config, sides, topic, maxTurnsText, maxSecondsText)
        null
    } catch (e: ConversationSetupException) {
        e.message
    }

    /**
     * Starts a run, replacing the transcript of the last one. The setup is checked first: when it can't run, the reason
     * is shown and nothing is sent.
     */
    fun start(config: AgentConfig, moderator: TextModerator?) {
        if (running) return
        val checked = try {
            planConversation(config, sides, topic, maxTurnsText, maxSecondsText)
        } catch (e: ConversationSetupException) {
            error = e.message
            return
        }
        error = null
        stop = null
        entries = emptyList()
        liveText = ""
        waitingSide = null
        handoffTo = null
        elapsedMs = 0L
        plan = checked
        phase = ConversationPhase.Live
        startedAt = clock()
        running = true
        val run = ++generation
        job = scope.launch {
            try {
                if (moderator != null && !moderator.safe(checked.topic)) {
                    if (run == generation) error = POLICY_PROMPT_BLOCKED
                    return@launch
                }
                val check: (suspend (String) -> Boolean)? =
                    moderator?.let { checker -> { text: String -> checker.safe(text) } }
                runConversation(checked, reply, clock, { event -> if (run == generation) apply(event, checked) },
                    handoffMillis, check)
            } catch (canceled: CancellationException) {
                // stop() and close() cancel the run: the Done event it reports already said how it ended.
            } finally {
                if (run == generation) {
                    running = false
                    job = null
                    waitingSide = null
                    handoffTo = null
                }
            }
        }
    }

    private fun apply(event: ConversationEvent, running: ConversationPlan) {
        when (event) {
            is ConversationEvent.Waiting -> {
                waitingSide = event.side
                handoffTo = null
                liveText = ""
            }
            is ConversationEvent.Live -> liveText = event.text
            is ConversationEvent.Replied -> {
                liveText = ""
                entries = entries + ConversationTurn(
                    side = event.side,
                    turn = entries.size + 1,
                    text = event.text,
                    model = event.model ?: running.targets[event.side].model,
                    usage = event.usage,
                )
            }
            is ConversationEvent.Handoff -> {
                handoffTo = event.side
                waitingSide = null
            }
            is ConversationEvent.Done -> {
                // A reply cut off mid-stream is kept, as a stopped main chat turn is.
                waitingSide?.let { side ->
                    if (liveText.isNotBlank()) {
                        entries = entries + ConversationTurn(side, entries.size + 1, liveText,
                            running.targets[side].model, notice = "Stopped before the reply finished.")
                    }
                }
                liveText = ""
                waitingSide = null
                handoffTo = null
                stop = event.stop
                event.error?.let { error = it }
                if (event.stop == ConversationStop.Moderated) error = POLICY_RESPONSE_WARNING
                elapsedMs = clock() - startedAt
            }
        }
    }

    /** The line under the mode's title: what is happening now, or how the last run ended. */
    fun statusText(): String {
        val side = waitingSide
        val next = handoffTo
        return when {
            running && side != null -> "Waiting for LLM ${side + 1}…"
            running && next != null -> "Passing the reply to LLM ${next + 1}…"
            running -> "Starting…"
            stop != null -> stop?.label() ?: ""
            else -> "Two models talk about a topic you set"
        }
    }

    /** The running score: replies given so far, and the time they took. */
    fun countText(): String {
        val given = entries.size
        val turns = plan?.maxTurns?.let { " / $it" } ?: ""
        val seconds = elapsedMs / 1000
        val limit = plan?.maxSeconds?.let { " / $it" } ?: ""
        return "$given$turns ${if (given == 1) "turn" else "turns"} · $seconds$limit s"
    }

    private suspend fun TextModerator.safe(text: String): Boolean = try {
        isSafe(text)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        true // the main chat also lets a message through when the checker itself fails
    }
}
