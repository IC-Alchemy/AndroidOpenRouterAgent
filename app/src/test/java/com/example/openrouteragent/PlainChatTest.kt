package com.example.openrouteragent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.TimeUnit

class PlainChatTest {
    private val http = chatHttpClient()

    private fun body() = JSONObject().put("model", "m")

    private fun request(server: MockWebServer) =
        plainChatRequest(server.url("/v1/chat/completions").toString(), "sk-secret", openRouter = false, body())

    private fun reply(content: Any) = JSONObject().put("choices", JSONArray().put(
        JSONObject().put("message", JSONObject().put("content", content)))).toString()

    private suspend fun failure(block: suspend () -> Unit): ChatRequestException = try {
        block()
        throw AssertionError("expected an error")
    } catch (e: ChatRequestException) {
        e
    }

    @Test
    fun onlyOpenRouterRequestsCarryAttribution() {
        val openRouter = plainChatRequest("https://a.test/v1", "sk-1", openRouter = true, body())
        assertEquals("POST", openRouter.method)
        assertEquals("Bearer sk-1", openRouter.header("Authorization"))
        assertEquals("application/json", openRouter.header("Accept"))
        assertEquals(OpenRouterAttribution.REFERER, openRouter.header("HTTP-Referer"))
        val other = plainChatRequest("https://a.test/v1", "sk-1", openRouter = false, body(), "text/event-stream")
        assertEquals("text/event-stream", other.header("Accept"))
        assertNull(other.header("HTTP-Referer"))
        assertNull(other.header("X-OpenRouter-Title"))
    }

    @Test
    fun httpErrorsShowATopLevelMessageWithoutTheKey() = runBlocking {
        MockWebServer().use { server ->
            repeat(2) {
                server.enqueue(MockResponse().setResponseCode(401).setBody("""{"message":"Bad key sk-secret"}"""))
            }
            val whole = failure { completeChat(http, request(server), "Acme", "sk-secret", 1_000_000) }
            val streamed = failure { streamChatCompletion(http, request(server), "Acme", "sk-secret") {} }
            for (e in listOf(whole, streamed)) {
                assertEquals("Acme HTTP 401. Bad key [API key]", e.message)
                assertEquals(401, e.code)
            }
        }
    }

    @Test
    fun anErrorWithoutAMessageNamesNoOtherProvider() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(500).setBody("""{"error":{}}"""))
            val e = failure { completeChat(http, request(server), "Acme", "sk-secret", 1_000_000) }
            assertEquals("Acme HTTP 500. The provider returned an error.", e.message)
        }
    }

    @Test
    fun replyTextJoinsOnlyTextParts() {
        val parts = JSONArray()
            .put(JSONObject().put("type", "text").put("text", "a"))
            .put(JSONObject().put("type", "reasoning").put("text", "x"))
            .put(JSONObject().put("type", "output_text").put("text", "b"))
        assertEquals("ab", chatReplyText(reply(parts), "Acme", ""))
    }

    @Test
    fun errorsAndRefusalsInAReplyHideTheKey() = runBlocking {
        val refusal = JSONObject().put("choices", JSONArray().put(JSONObject().put("message",
            JSONObject().put("content", JSONObject.NULL).put("refusal", "No, sk-secret")))).toString()
        assertEquals("No, [API key]", failure { chatReplyText(refusal, "Acme", "sk-secret") }.message)
        val error = """{"error":{"message":"Bad sk-secret"}}"""
        assertEquals("Bad [API key]", failure { chatReplyText(error, "Acme", "sk-secret") }.message)
    }

    @Test
    fun unusableRepliesSayWhy() = runBlocking {
        listOf(
            "<html>Sign in to Wi-Fi</html>" to "Acme returned an invalid JSON response.",
            """{"choices":[]}""" to "Acme returned no completion choices.",
            """{"choices":[{}]}""" to "Acme returned no completion message.",
            reply("") to "Acme returned an empty completion.",
        ).forEach { (body, message) ->
            assertEquals(message, failure { chatReplyText(body, "Acme", "") }.message)
        }
    }

    @Test
    fun aReplyOverTheCapIsRejected() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("x".repeat(1_000_001)))
            val e = failure { completeChat(http, request(server), "Acme", "sk-secret", 1_000_000) }
            assertEquals("Acme response exceeded 1 MB.", e.message)
        }
    }

    @Test
    fun cancellingCancelsTheCall() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val job = launch(Dispatchers.Default) {
                completeChat(http, request(server), "Acme", "sk-secret", 1_000_000)
            }
            assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            withTimeout(5_000) { job.cancelAndJoin() }
            assertEquals(0, http.dispatcher.runningCallsCount())
        }
    }

    @Test
    fun aWholeCallTimeoutSaysTimedOut() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val quick = http.newBuilder().callTimeout(500, TimeUnit.MILLISECONDS).build()
            val e = failure { completeChat(quick, request(server), "Acme", "sk-secret", 1_000_000) }
            assertEquals("Acme timed out.", e.message)
        }
    }

    @Test
    fun anUnreachableProviderAsksToCheckTheConnection() = runBlocking {
        val server = MockWebServer()
        val request = request(server)
        server.shutdown()
        val e = failure { completeChat(http, request, "Acme", "sk-secret", 1_000_000) }
        assertEquals("Could not connect to Acme. Check your connection.", e.message)
    }

    private val titleTarget = ConversationTarget(
        "unused", "sk-secret", "m", "OpenRouter", openRouter = true, includeUsageInStream = false)

    @Test
    fun aTitleIsEmptyWhenTheCallFails() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(500).setBody("{}"))
            server.enqueue(MockResponse().setBody(reply("Title: Bike chain repair.")))
            val titler = ChatTitler(http, server.url("/api/v1/"))
            assertEquals("", titler.suggest(titleTarget, "My chain slips"))
            assertEquals("Bike chain repair", titler.suggest(titleTarget, "My chain slips"))
        }
    }

    @Test
    fun cancellingATitleCancelsItsCall() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val titler = ChatTitler(http, server.url("/api/v1/"))
            val job = launch(Dispatchers.Default) { titler.suggest(titleTarget, "My chain slips") }
            assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            withTimeout(5_000) { job.cancelAndJoin() }
            assertEquals(0, http.dispatcher.runningCallsCount())
        }
    }
}
