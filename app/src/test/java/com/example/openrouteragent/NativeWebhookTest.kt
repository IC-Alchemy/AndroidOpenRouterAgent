package com.example.openrouteragent

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class NativeWebhookTest {
    private fun ip(vararg octets: Int) = InetAddress.getByAddress(ByteArray(octets.size) { octets[it].toByte() })

    @Test
    fun privateAndLocalAddressesAreNotPublic() {
        listOf(ip(127, 0, 0, 1), ip(10, 1, 2, 3), ip(172, 16, 0, 1), ip(192, 168, 1, 1), ip(169, 254, 169, 254),
            ip(100, 64, 0, 1), ip(0, 0, 0, 0), ip(224, 0, 0, 1), ip(255, 255, 255, 255), ip(198, 18, 0, 1),
            ip(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1), ip(0xfd, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1),
            ip(0xfe, 0x80, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1),
            ip(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x7f, 0, 0, 1), ip(0, 0x64, 0xff, 0x9b, 0, 0, 0, 0, 0, 0, 0, 0, 0x7f, 0, 0, 1),
            ip(0x20, 0x02, 0x7f, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)).forEach { assertFalse(it.toString(), isPublicAddress(it)) }
    }

    @Test
    fun publicAddressesPass() {
        listOf(ip(8, 8, 8, 8), ip(1, 1, 1, 1), ip(172, 32, 0, 1), ip(0x26, 0x06, 0x47, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x11, 0x11))
            .forEach { assertTrue(it.toString(), isPublicAddress(it)) }
    }

    @Test
    fun requestsThatCouldReachAnotherPlaceAreRefusedBeforeAnyConnection() {
        val webhook = NativeWebhook()
        listOf("http://example.com/a", "https://example.com:8443/a", "https://user:pw@example.com/a", "https://example.com/a#x",
            "not a url", "").forEach {
            val reply = webhook.call(JSONObject().put("url", it).put("method", "GET"), setOf("example.com"))
            assertFalse(it, reply.getBoolean("ok"))
            assertEquals(it, "blocked", reply.getString("kind"))
        }
        assertEquals("blocked", webhook.call(JSONObject().put("url", "https://example.com/a").put("method", "DELETE"), setOf("example.com")).getString("kind"))
    }

    @Test
    fun addressLiteralsAreCheckedBeforeAnyConnection() {
        val webhook = NativeWebhook()
        listOf("https://127.0.0.1/a", "https://10.0.0.1/a", "https://[::1]/a", "https://169.254.169.254/a", "https://[fec0::1]/a")
            .forEach {
                val host = it.substringAfter("://").substringBefore('/').trim('[', ']')
                val reply = webhook.call(JSONObject().put("url", it).put("method", "GET"), setOf(host))
                assertEquals(it, "blocked", reply.getString("kind"))
            }
    }

    @Test
    fun hostsOutsideTheSavedToolsAreRefused() {
        val webhook = NativeWebhook()
        val reply = webhook.call(JSONObject().put("url", "https://evil.example.org/a").put("method", "GET"), setOf("api.crossref.org"))
        assertFalse(reply.getBoolean("ok"))
        assertEquals("blocked", reply.getString("kind"))
        assertEquals("blocked", webhook.call(JSONObject().put("url", "https://api.crossref.org/a").put("method", "GET"), emptySet()).getString("kind"))
    }
}
