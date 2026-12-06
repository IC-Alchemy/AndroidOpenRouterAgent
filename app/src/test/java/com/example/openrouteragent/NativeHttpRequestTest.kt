package com.example.openrouteragent

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class NativeHttpRequestTest {
    private val sender = NativeHttpRequest()

    private fun send(request: JSONObject) = sender.send(request).also { assertFalse(it.toString(), it.getBoolean("ok")) }

    @Test
    fun addressesThatCouldReachAnotherPlaceAreRefusedBeforeAnyConnection() {
        listOf("http://example.com/a", "https://example.com:8443/a", "https://user:pw@example.com/a", "not a url", "",
            "https://127.0.0.1/a", "https://10.0.0.1/a", "https://[::1]/a").forEach {
            assertEquals(it, "blocked", send(JSONObject().put("url", it).put("method", "GET")).getString("kind"))
        }
    }

    @Test
    fun unknownMethodsAndConnectionHeadersAreRefused() {
        assertEquals("blocked", send(JSONObject().put("url", "https://example.com").put("method", "TRACE")).getString("kind"))
        listOf("Host", "content-length", "Transfer-Encoding", "Connection", "Proxy-Authorization", "Proxy-Anything").forEach {
            val reply = send(JSONObject().put("url", "https://example.com").put("method", "GET")
                .put("headers", JSONObject().put(it, "x")))
            assertEquals(it, "blocked", reply.getString("kind"))
        }
    }

    @Test
    fun badHeadersAndBodiesAreRefused() {
        val base = { JSONObject().put("url", "https://example.com").put("method", "POST") }
        assertEquals("invalid", send(base().put("headers", JSONObject().put("X-Test", "a\r\nInjected: 1"))).getString("kind"))
        assertEquals("invalid", send(base().put("headers", JSONObject().put("Bad Name", "a"))).getString("kind"))
        assertEquals("invalid", send(base().put("body", "x".repeat(NativeHttpRequest.MAX_REQUEST_BYTES + 1))).getString("kind"))
        assertEquals("invalid", send(base().put("bodyBase64", "***")).getString("kind"))
        assertEquals("invalid", send(JSONObject().put("url", "https://example.com").put("method", "GET").put("body", "{}")).getString("kind"))
        assertEquals("invalid", send(JSONObject().put("url", "https://example.com").put("method", "HEAD").put("body", "{}")).getString("kind"))
    }
}
