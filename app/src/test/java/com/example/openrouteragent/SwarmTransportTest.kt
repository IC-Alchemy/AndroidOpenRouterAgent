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
    @Test fun resultRequestsCarryTheSecretButNoKey() {
        val api = SwarmApiClient(SwarmServer("https://example.com/swarm","test-secret"))
        assertEquals("/swarm/v1/swarms/r/result", api.resultRequest("r").url.encodedPath)
        assertEquals("/swarm/v1/swarms/r/result/download", api.resultDownloadRequest("r").url.encodedPath)
        val file = api.resultFileRequest("r", "site/index page.html")
        assertEquals("/swarm/v1/swarms/r/result/file", file.url.encodedPath)
        assertEquals("site/index page.html", file.url.queryParameter("path"))
        for (request in listOf(api.resultRequest("r"), api.resultDownloadRequest("r"), file)) {
            assertNull(request.header("X-OpenRouter-Key"))
            assertEquals("test-secret", request.header("X-Swarm-Dev-Secret"))
        }
    }
    @Test fun resultManifestDecodes() {
        val result = swarmJson.decodeFromString<SwarmResult>("""{"runId":"r","goal":"g","status":"COMPLETED","ended":true,"source":"files",
            "primary":"site/index.html","files":[{"path":"site/index.html","size":12,"mime":"text/html","version":2,"ownerNodeId":"lead",
            "ownerName":"Lead","updatedAt":5,"extra":1},{"path":"site/style.css","size":4,"mime":"text/css"}],"totalBytes":16,
            "download":{"filename":"g.zip","mime":"application/zip","kind":"zip"},"summary":"Built it.","future":true}""")
        assertEquals("index.html", result.primaryFile!!.name)
        assertEquals("zip", result.download!!.kind)
        assertEquals(16L, result.totalBytes)
        assertNull(swarmJson.decodeFromString<SwarmResult>("""{"runId":"r"}""").primaryFile)
    }
    @Test(expected = IllegalArgumentException::class) fun rejectsCleartext() {
        SwarmApiClient(SwarmServer("http://example.com","test-secret"))
    }
}
