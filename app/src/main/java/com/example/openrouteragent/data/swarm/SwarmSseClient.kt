package com.example.openrouteragent.data.swarm

import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import java.io.IOException
import java.util.concurrent.TimeUnit

internal sealed interface SwarmStreamUpdate {
    data object Open : SwarmStreamUpdate
    data class Event(val value: SwarmEvent) : SwarmStreamUpdate
}
internal class SwarmSseClient(private val api: SwarmApiClient) {
    fun stream(runId: String, after: Long): Flow<SwarmStreamUpdate> = callbackFlow {
        val client = api.http.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).build()
        val source = EventSources.createFactory(client).newEventSource(
            api.request("v1","swarms",runId,"stream", after = after).header("Accept","text/event-stream").build(),
            object : EventSourceListener() {
                override fun onOpen(eventSource: EventSource, response: Response) {
                    if (trySend(SwarmStreamUpdate.Open).isFailure) close(IOException("SSE queue full"))
                }
                override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
                    try {
                        val event = swarmJson.decodeFromString<SwarmEvent>(data)
                        if (id != null && id.toLongOrNull() != event.eventId) throw IOException("SSE event ID mismatch")
                        if (trySend(SwarmStreamUpdate.Event(event)).isFailure) close(IOException("SSE queue full"))
                    } catch (_: Exception) { close(IOException("Invalid swarm event")) }
                }
                override fun onClosed(eventSource: EventSource) { close() }
                override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                    close(IOException("Swarm stream disconnected" + (response?.code?.let { " (HTTP $it)" } ?: "")))
                }
            })
        awaitClose { source.cancel() }
    }.buffer(256)
}
