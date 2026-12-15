package io.homeassistant.companion.android.common.data.websocket

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Represents a request to be sent over the WebSocket connection.
 *
 * @param message Map that holds the websocket message contents (excluding the ID, which is added internally)
 * @param session If set, only send on this authenticated connection. Never reconnect for this request.
 * @param timeout The maximum duration to wait for a response. Defaults to 30 seconds.
 */
internal data class WebSocketRequest(
    val message: Map<String, Any?>,
    val timeout: Duration = 30.seconds,
    val session: WebSocketSession? = null,
) {
    override fun toString(): String = "WebSocketRequest(type=${message["type"]}, timeout=$timeout)"
}

/** Identity of one authenticated connection. Carries neither the socket nor any credentials. */
internal class WebSocketSession
