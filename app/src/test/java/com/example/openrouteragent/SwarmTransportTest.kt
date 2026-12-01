package com.example.openrouteragent

import com.example.openrouteragent.data.swarm.*
import org.junit.Assert.*
import org.junit.Test

class SwarmTransportTest {
    @Test fun keyOnlyOnLaunchAndNoRedirects() {
        val api = SwarmApiClient(SwarmServer("https://example.com/swarm","test-secret"))
        val launch = api.launchRequest(SwarmLaunch("test", agents = emptyList()),"test-router-key")
        assertEquals("test-router-key", launch.header("X-OpenRouter-Key"))
        assertEquals("test-secret", launch.header("X-Swarm-Dev-Secret"))
        assertEquals("/swarm/v1/swarms", launch.url.encodedPath)
        for (request in listOf(api.request("health").build(), api.request("v1","swarms","r","snapshot").build(),
            api.request("v1","swarms","r","stream", after = 42).build(),
            api.request("v1","swarms","r","stop").build(), api.request("v1","swarms","r","interject").build())) {
            assertNull(request.header("X-OpenRouter-Key"))
            assertEquals("test-secret",request.header("X-Swarm-Dev-Secret"))
        }
        assertEquals("42",api.request("v1","swarms","r","stream",after=42).build().url.queryParameter("afterEventId"))
        assertFalse(api.http.followRedirects)
        assertFalse(api.http.retryOnConnectionFailure)
    }
    @Test(expected = IllegalArgumentException::class) fun rejectsCleartext() {
        SwarmApiClient(SwarmServer("http://example.com","test-secret"))
    }
}
