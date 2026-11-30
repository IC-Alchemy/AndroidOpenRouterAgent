package com.example.openrouteragent

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationModeTest {
    private val config = AgentConfig(
        apiKey = "sk-or-secret",
        openAiKey = "sk-openai-secret",
        modelProviders = listOf(ModelProvider("acme", "Acme", "https://api.acme.test/v1", apiKey = "acme-secret")),
    )

    private fun sides(first: String = "vendor/one", second: String = "vendor/two") =
        listOf(ConversationSide(first), ConversationSide(second))

    private fun plan(
        first: String = "vendor/one",
        second: String = "vendor/two",
        topic: String = "Is a hotdog a sandwich?",
        turns: String = "4",
        seconds: String = "",
    ) = planConversation(config, sides(first, second), topic, turns, seconds)

    private fun setupError(
        first: String = "vendor/one",
        second: String = "vendor/two",
        topic: String = "A topic",
        turns: String = "4",
        seconds: String = "",
    ): String? = try {
        planConversation(config, sides(first, second), topic, turns, seconds)
        null
    } catch (e: ConversationSetupException) {
        e.message
    }

    // ---- the setup ----

    @Test
    fun aRunNeedsATurnLimitOrATimeLimit() {
        assertEquals("Set a turn or time limit.", setupError(turns = "", seconds = ""))
        assertNull(setupError(turns = "3", seconds = ""))
        assertNull(setupError(turns = "", seconds = "30"))
        assertNull(setupError(turns = "3", seconds = "30"))
    }

    @Test
    fun aLimitThatIsNotAWholePositiveNumberIsRefused() {
        assertEquals("The turn limit must be a positive whole number.", turnLimitError("0"))
        assertEquals("The turn limit must be a positive whole number.", turnLimitError("-2"))
        assertEquals("The turn limit must be a positive whole number.", turnLimitError("1.5"))
        assertEquals("The turn limit must be a positive whole number.", turnLimitError("many"))
        assertNull(turnLimitError("7"))
        assertNull(turnLimitError(""))
        assertEquals("Enter a time limit from 1 to $MAX_CONVERSATION_SECONDS seconds.", secondsLimitError("0"))
        assertEquals("Enter a time limit from 1 to $MAX_CONVERSATION_SECONDS seconds.",
            secondsLimitError("${MAX_CONVERSATION_SECONDS + 1}"))
        assertNull(secondsLimitError("$MAX_CONVERSATION_SECONDS"))
        assertNull(secondsLimitError(""))
    }

    @Test
    fun bothSidesNeedAModel() {
        assertEquals("Choose a model for each side.", setupError(first = ""))
        assertEquals("Choose a model for each side.", setupError(second = ""))
    }

    @Test
    fun anEmptyTopicIsRefused() {
        assertEquals("Enter a conversation topic.", setupError(topic = "   "))
    }

    @Test
    fun aMissingKeyNamesWhatToAddAndWhere() {
        val noOpenRouter = config.copy(apiKey = "")
        assertEquals("Add your OpenRouter API key in Settings first.",
            conversationSideError(noOpenRouter, "vendor/one"))
        val noOpenAi = config.copy(openAiKey = "")
        assertEquals("Add your OpenAI API key in Settings first.",
            conversationSideError(noOpenAi, "${OPENAI_MODEL_PREFIX}chat-latest"))
        val noProviderKey = config.copy(modelProviders = listOf(ModelProvider("acme", "Acme", "https://api.acme.test/v1")))
        assertEquals("Add your Acme API key in Settings first.",
            conversationSideError(noProviderKey, "custom/acme/llama"))
        // Nothing is reported while a side is still empty: its model button already asks for a model.
        assertNull(conversationSideError(config, ""))
    }

    @Test
    fun aSideWithNoModelStillStopsARunRatherThanSendingNowhere() {
        val broken = config.copy(apiKey = "")
        assertEquals("Add your OpenRouter API key in Settings first.",
            try {
                planConversation(broken, sides(), "A topic", "4", "")
                null
            } catch (e: ConversationSetupException) {
                e.message
            })
    }

    @Test
    fun thePlanKeepsBothLimitsAndTrimsTheTopic() {
        val checked = plan(topic = "  Talk about phones  ", turns = "6", seconds = "90")
        assertEquals("Talk about phones", checked.topic)
        assertEquals(6, checked.maxTurns)
        assertEquals(90, checked.maxSeconds)
    }

    // ---- where the turns go ----

    @Test
    fun eachKindOfModelGoesToItsOwnProvider() {
        val openRouter = conversationTarget(config, "vendor/two")
        assertEquals(SIDE_OPENROUTER_URL, openRouter.url)
        assertEquals("sk-or-secret", openRouter.apiKey)
        assertEquals("vendor/two", openRouter.model)
        assertEquals("OpenRouter", openRouter.label)
        assertTrue(openRouter.openRouter)

        val direct = conversationTarget(config, "${OPENAI_MODEL_PREFIX}chat-latest")
        assertEquals(SIDE_OPENAI_URL, direct.url)
        assertEquals("sk-openai-secret", direct.apiKey)
        assertEquals("chat-latest", direct.model)
        assertEquals("OpenAI", direct.label)
        assertFalse(direct.openRouter)

        val custom = conversationTarget(config, "custom/acme/llama-3")
        assertEquals("https://api.acme.test/v1/chat/completions", custom.url)
        assertEquals("acme-secret", custom.apiKey)
        assertEquals("llama-3", custom.model)
        assertEquals("Acme", custom.label)
        assertFalse(custom.openRouter)
    }

    @Test
    fun onlyOpenAiDirectAsksForUsageOnTheStream() {
        val openRouter = conversationRequestBody(conversationTarget(config, "vendor/two"), "sys", emptyList(), "hi")
        assertFalse(openRouter.has("stream_options"))
        val direct = conversationRequestBody(
            conversationTarget(config, "${OPENAI_MODEL_PREFIX}chat-latest"), "sys", emptyList(), "hi")
        assertTrue(direct.getJSONObject("stream_options").getBoolean("include_usage"))
        val custom = conversationRequestBody(conversationTarget(config, "custom/acme/llama-3"), "sys", emptyList(), "hi")
        assertFalse(custom.has("stream_options"))
    }

    @Test
    fun aTurnCarriesTheSystemMessageThenTheSidesOwnHistoryThenThePrompt() {
        val body = conversationRequestBody(
            conversationTarget(config, "vendor/two"),
            "You are LLM 2.",
            listOf(SideTextMessage(true, "the topic"), SideTextMessage(false, "my last reply")),
            "the other side's reply",
        )
        val messages = body.getJSONArray("messages")
        assertEquals(4, messages.length())
        assertEquals("system", messages.getJSONObject(0).getString("role"))
        assertEquals("You are LLM 2.", messages.getJSONObject(0).getString("content"))
        assertEquals("user", messages.getJSONObject(1).getString("role"))
        assertEquals("the topic", messages.getJSONObject(1).getString("content"))
        assertEquals("assistant", messages.getJSONObject(2).getString("role"))
        assertEquals("my last reply", messages.getJSONObject(2).getString("content"))
        assertEquals("user", messages.getJSONObject(3).getString("role"))
        assertEquals("the other side's reply", messages.getJSONObject(3).getString("content"))
        // The provider is sent its own model ID, without the app's prefixes.
        assertEquals("vendor/two", body.getString("model"))
        assertTrue(body.getBoolean("stream"))
    }

    @Test
    fun theSystemMessageCarriesTheSidesBeliefsWhenItHasSome() {
        val plain = conversationSystemPrompt(1, 2, "")
        assertTrue(plain.contains("You are LLM 2"))
        assertFalse(plain.contains("The perspective you argue from"))

        val withBeliefs = conversationSystemPrompt(0, 2, "  Question every premise.  ")
        assertTrue(withBeliefs.contains("You are LLM 1"))
        assertTrue(withBeliefs.contains("The perspective you argue from:\nQuestion every premise."))
    }

    // ---- the run ----

    /** A stand-in for the provider calls: canned replies, and a record of what each turn was asked. */
    private class FakeReply(var answer: (Int) -> String = { "reply $it" }) {
        val prompts = mutableListOf<String>()
        val histories = mutableListOf<List<SideTextMessage>>()
        val targets = mutableListOf<ConversationTarget>()
        var failure: (() -> Throwable)? = null

        val reply: ConversationReply = { target, _, history, prompt, onText ->
            val index = prompts.size
            targets += target
            // A copy: the run keeps appending to its own list as the conversation goes on.
            histories += history.toList()
            prompts += prompt
            failure?.invoke()?.let { throw it }
            val text = answer(index)
            onText(text)
            SideReply(text, target.model, null)
        }
    }

    @Test
    fun theTwoSidesAlternateUntilTheTurnLimitAndEachAnswersTheOther() = runTest {
        val fake = FakeReply { "reply $it" }
        val events = mutableListOf<ConversationEvent>()
        runConversation(plan(topic = "the topic", turns = "3"), fake.reply, { 0L }, { events += it },
            handoffMillis = 0)

        // The topic opens the conversation, then each side is asked the other side's last reply.
        assertEquals(listOf("the topic", "reply 0", "reply 1"), fake.prompts)
        assertEquals(listOf("vendor/one", "vendor/two", "vendor/one"), fake.targets.map { it.model })
        assertEquals(ConversationStop.Turns, (events.last() as ConversationEvent.Done).stop)
        assertEquals(listOf(0, 1, 0), events.filterIsInstance<ConversationEvent.Replied>().map { it.side })
    }

    @Test
    fun aSideKeepsItsOwnHistoryAndNeverSeesItsOwnTurnAsThePrompt() = runTest {
        val fake = FakeReply { "reply $it" }
        runConversation(plan(topic = "the topic", turns = "4"), fake.reply, { 0L }, {}, handoffMillis = 0)

        // The first turn from each side has nothing behind it; after that a side's own words are its assistant turn,
        // and the prompt it answers is the other side's last reply.
        assertEquals(emptyList<SideTextMessage>(), fake.histories[0])
        assertEquals(emptyList<SideTextMessage>(), fake.histories[1])
        assertEquals(listOf(true to "the topic", false to "reply 0"), fake.histories[2].map { it.fromUser to it.text })
        assertEquals(listOf(true to "reply 0", false to "reply 1"), fake.histories[3].map { it.fromUser to it.text })
    }

    @Test
    fun aReplyIsReportedAsItArrivesAndTheNextSideIsNamed() = runTest {
        val events = mutableListOf<ConversationEvent>()
        val fake = FakeReply { "hello" }
        runConversation(plan(turns = "2"), fake.reply, { 0L }, { events += it }, handoffMillis = 0)

        val live = events.filterIsInstance<ConversationEvent.Live>()
        assertEquals(listOf(0, 1), live.map { it.side })
        assertTrue(live.all { it.text == "hello" })
        // The handoff names who goes next, and the run ends on the turn limit instead of asking for another.
        assertEquals(listOf(1), events.filterIsInstance<ConversationEvent.Handoff>().map { it.side })
        assertEquals(listOf(0, 1), events.filterIsInstance<ConversationEvent.Waiting>().map { it.side })
    }

    @Test
    fun theTimeLimitEndsARunEvenWhileAReplyIsStillComing() = runTest {
        val events = mutableListOf<ConversationEvent>()
        val slow: ConversationReply = { _, _, _, _, _ -> delay(5_000); SideReply("too late", null, null) }
        runConversation(plan(turns = "", seconds = "1"), slow, { 0L }, { events += it }, handoffMillis = 0)

        assertEquals(ConversationStop.Time, (events.last() as ConversationEvent.Done).stop)
        assertTrue(events.none { it is ConversationEvent.Replied })
    }

    @Test
    fun aRunWithNoTimeLimitIsNotCutOffByItsOwnTimeout() = runTest {
        // A missing time limit used to reach the timeout as Long.MAX_VALUE, whose deadline arithmetic overflows.
        val events = mutableListOf<ConversationEvent>()
        val slow: ConversationReply = { _, _, _, _, _ -> delay(60_000); SideReply("worth the wait", null, null) }
        runConversation(plan(turns = "1", seconds = ""), slow, { 0L }, { events += it }, handoffMillis = 0)

        assertEquals(ConversationStop.Turns, (events.last() as ConversationEvent.Done).stop)
        assertEquals(listOf("worth the wait"), events.filterIsInstance<ConversationEvent.Replied>().map { it.text })
    }

    @Test
    fun aRunTheUserStopsSaysSo() = runTest {
        val events = mutableListOf<ConversationEvent>()
        val started = CompletableDeferred<Unit>()
        val waiting: ConversationReply = { _, _, _, _, _ ->
            started.complete(Unit)
            awaitCancellation()
        }
        val job = launch { runConversation(plan(), waiting, { 0L }, { events += it }, handoffMillis = 0) }
        started.await()
        job.cancel()
        job.join()

        assertEquals(ConversationStop.Stopped, (events.last() as ConversationEvent.Done).stop)
    }

    @Test
    fun aFailureEndsTheRunWithoutEchoingAnApiKey() = runTest {
        val events = mutableListOf<ConversationEvent>()
        val fake = FakeReply()
        fake.failure = { SideRequestException("OpenRouter HTTP 401. bad key sk-or-secret") }
        runConversation(plan(), fake.reply, { 0L }, { events += it }, handoffMillis = 0)

        val done = events.last() as ConversationEvent.Done
        val reported = done.error
        assertEquals(ConversationStop.Error, done.stop)
        assertTrue(reported != null && reported.contains("[API key]"))
        assertFalse(reported != null && reported.contains("sk-or-secret"))
    }

    @Test
    fun aReplyHiddenByTheContentCheckEndsTheRunAndIsNeverStreamed() = runTest {
        val events = mutableListOf<ConversationEvent>()
        val fake = FakeReply { "something the check refuses" }
        runConversation(plan(turns = "4"), fake.reply, { 0L }, { events += it }, handoffMillis = 0) { false }

        assertEquals(ConversationStop.Moderated, (events.last() as ConversationEvent.Done).stop)
        assertTrue(events.none { it is ConversationEvent.Live || it is ConversationEvent.Replied })
    }

    // ---- the mode's own state ----

    @Test
    fun startingReplacesTheTranscriptAndCountsTheTurns() = runTest {
        val scope = TestScope(StandardTestDispatcher())
        val model = ConversationModeModel(scope, FakeReply { "reply $it" }.reply, clock = { 0L }, handoffMillis = 0)
        model.open("vendor/one")
        // The main chat's model is suggested to both sides, so the mode is usable without touching either picker.
        assertEquals("vendor/one", model.sides[0].modelId)
        assertEquals("vendor/one", model.sides[1].modelId)
        model.setModel(1, "vendor/two")

        model.topic = "A topic"
        model.maxTurnsText = "2"
        model.start(config, null)
        scope.advanceUntilIdle()

        assertEquals(2, model.entries.size)
        assertEquals(listOf(0, 1), model.entries.map { it.side })
        assertEquals(listOf("vendor/one", "vendor/two"), model.entries.map { it.model })
        assertEquals(listOf(1, 2), model.entries.map { it.turn })
        assertFalse(model.running)
        assertEquals(ConversationStop.Turns, model.stop)
        assertEquals("Turn limit reached", model.statusText())
        assertEquals("2 / 2 turns · 0 s", model.countText())
    }

    @Test
    fun aSetupThatCannotRunShowsWhyInsteadOfSending() = runTest {
        val scope = TestScope(StandardTestDispatcher())
        val fake = FakeReply()
        val model = ConversationModeModel(scope, fake.reply, clock = { 0L }, handoffMillis = 0)
        model.open("")
        model.topic = "A topic"
        model.start(config, null) // neither side has a model
        scope.advanceUntilIdle()

        assertEquals("Choose a model for each side.", model.error)
        assertTrue(fake.prompts.isEmpty())
        assertTrue(model.entries.isEmpty())
        assertFalse(model.running)
        assertEquals(ConversationPhase.Setup, model.phase)

        model.setModel(0, "vendor/one")
        model.setModel(1, "vendor/two")
        model.start(config, null) // no limit set
        scope.advanceUntilIdle()
        assertEquals("Set a turn or time limit.", model.error)
        assertTrue(fake.prompts.isEmpty())
    }

    @Test
    fun leavingTheModeStopsARunInProgress() = runTest {
        val scope = TestScope(StandardTestDispatcher())
        val waiting: ConversationReply = { _, _, _, _, _ -> awaitCancellation() }
        val model = ConversationModeModel(scope, waiting, clock = { 0L }, handoffMillis = 0)
        model.open("vendor/one")
        model.topic = "A topic"
        model.maxTurnsText = "5"
        model.start(config, null)
        // runCurrent, not advanceUntilIdle: the reply never returns, and advancing the clock would reach the timeout.
        scope.runCurrent()
        assertTrue(model.running)

        model.close()
        scope.runCurrent()
        assertFalse(model.running)
        assertFalse(model.isOpen)
        assertEquals(ConversationStop.Stopped, model.stop)
    }

    @Test
    fun theStatusLineNamesTheSideBeingWaitedFor() = runTest {
        val scope = TestScope(StandardTestDispatcher())
        val waiting: ConversationReply = { _, _, _, _, _ -> awaitCancellation() }
        val model = ConversationModeModel(scope, waiting, clock = { 0L }, handoffMillis = 0)
        model.open("vendor/one")
        model.topic = "A topic"
        model.maxTurnsText = "5"
        assertEquals("Two models talk about a topic you set", model.statusText())

        model.start(config, null)
        scope.runCurrent()
        assertEquals("Waiting for LLM 1…", model.statusText())
        model.stop()
        scope.runCurrent()
        assertEquals("Conversation stopped", model.statusText())
    }

    @Test
    fun aBlockedTopicNeverReachesAModel() = runTest {
        val scope = TestScope(StandardTestDispatcher())
        val fake = FakeReply()
        val model = ConversationModeModel(scope, fake.reply, clock = { 0L }, handoffMillis = 0)
        model.open("vendor/one")
        model.topic = "A topic"
        model.maxTurnsText = "2"
        model.start(config, object : TextModerator {
            override suspend fun isSafe(text: String) = false
        })
        scope.advanceUntilIdle()

        assertEquals(POLICY_PROMPT_BLOCKED, model.error)
        assertTrue(fake.prompts.isEmpty())
    }

    // ---- the wire ----

    @Test
    fun aTurnIsSentAsAPlainToolFreeChatCompletion() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
                .setBody("data: {\"model\":\"vendor/two\",\"choices\":[{\"delta\":{\"content\":\"Hello\"}}]}\n\n" +
                    "data: {\"choices\":[{\"delta\":{\"content\":\" there\"}}]}\n\ndata: [DONE]\n\n"))
            runBlocking {
                val target = conversationTarget(config, "vendor/two")
                    .copy(url = server.url("/api/v1/chat/completions").toString())
                val reply = ConversationClient().reply(
                    target, "You are LLM 1.", listOf(SideTextMessage(false, "my last reply")), "the opening topic") {}
                assertEquals("Hello there", reply.text)
                assertEquals("vendor/two", reply.model)
            }
            val sent = server.takeRequest()
            assertTrue(sent.getHeader("Authorization")!!.startsWith("Bearer sk-or-secret"))
            val body = JSONObject(sent.body.readUtf8())
            assertEquals("vendor/two", body.getString("model"))
            assertFalse(body.has("tools"))
            val messages = body.getJSONArray("messages")
            assertEquals("You are LLM 1.", messages.getJSONObject(0).getString("content"))
            assertEquals("the opening topic", messages.getJSONObject(messages.length() - 1).getString("content"))
        }
    }

    @Test
    fun aProviderErrorIsShownWithItsReasonAndWithoutTheKey() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(429)
                .setBody("{\"error\":{\"message\":\"Rate limited for sk-or-secret\"}}"))
            runBlocking {
                val target = conversationTarget(config, "vendor/two")
                    .copy(url = server.url("/api/v1/chat/completions").toString())
                val failure = try {
                    ConversationClient().reply(target, "sys", emptyList(), "hi") {}
                    null
                } catch (e: SideRequestException) {
                    e.message
                }
                assertEquals("OpenRouter HTTP 429. Rate limited for [API key]", failure)
            }
        }
    }
}
