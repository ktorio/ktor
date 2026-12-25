/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.websocket

import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.http.websocket.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.util.*
import io.ktor.util.logging.*
import io.ktor.utils.io.*
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
import kotlinx.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.milliseconds

/**
 * An [OutgoingContent] response object that could be used to `respond()`: it will cause application engine to
 * perform HTTP upgrade and start websocket RAW session.
 *
 * Please note that you generally shouldn't use this object directly but use [WebSockets] plugin with routing builders
 * [webSocket] instead.
 *
 * [handle] function is applied to a session and as far as it is a RAW session, you should handle all low-level
 * frames yourself and deal with ping/pongs, timeouts, close frames, frame fragmentation and so on.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.websocket.WebSocketUpgrade)
 *
 * @param call that is starting web socket session
 * @param protocol web socket negotiated protocol name (optional)
 * @param installExtensions specifies if WebSocket extensions should be installed in current session.
 * @param handle function that is started once HTTP upgrade complete and the session will end once this function exit
 */
public class WebSocketUpgrade(
    public val call: ApplicationCall,
    @Suppress("MemberVisibilityCanBePrivate") public val protocol: String? = null,
    private val installExtensions: Boolean = false,
    public val handle: suspend WebSocketSession.() -> Unit
) : OutgoingContent.ProtocolUpgrade() {

    /**
     * An [OutgoingContent] response object that could be used to `respond()`: it will cause application engine to
     * perform HTTP upgrade and start websocket RAW session.
     *
     * Please note that you generally shouldn't use this object directly but use [WebSockets] plugin with routing builders
     * [webSocket] instead.
     *
     * [handle] function is applied to a session and as far as it is a RAW session, you should handle all low-level
     * frames yourself and deal with ping/pongs, timeouts, close frames, frame fragmentation and so on.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.websocket.WebSocketUpgrade.WebSocketUpgrade)
     *
     * @param call that is starting web socket session
     * @param protocol web socket negotiated protocol name (optional)
     * @param handle function that is started once HTTP upgrade complete and the session will end once this function exit
     */
    public constructor(
        call: ApplicationCall,
        protocol: String? = null,
        handle: suspend WebSocketSession.() -> Unit
    ) : this(call, protocol, installExtensions = false, handle)

    private val key = call.request.header(HttpHeaders.SecWebSocketKey)
    private val plugin = call.application.plugin(WebSockets)

    override val headers: Headers

    init {
        headers = Headers.build {
            append(HttpHeaders.Upgrade, "websocket")
            append(HttpHeaders.Connection, "Upgrade")
            if (key != null) {
                append(HttpHeaders.SecWebSocketAccept, websocketServerAccept(key))
            }
            if (protocol != null) {
                append(HttpHeaders.SecWebSocketProtocol, protocol)
            }

            val extensionsToUse = writeExtensions()
            call.attributes.put(WebSockets.EXTENSIONS_KEY, extensionsToUse)
        }
    }

    override suspend fun upgrade(
        input: ByteReadChannel,
        output: ByteWriteChannel,
        engineContext: CoroutineContext,
        userContext: CoroutineContext
    ): Job {
        val context = call.coroutineContext + engineContext

        // Owns the session. Cancelling or failing the raw session must not cancel the handler.
        return CoroutineScope(context).launch(WebSocketHandlerCoroutineName) {
            supervisorScope {
                val owner = coroutineContext.job
                call.attributes.put(WebSocketSupervisorKey, owner)

                val webSocket = RawWebSocket(
                    input,
                    output,
                    plugin.maxFrameSize,
                    plugin.masking,
                    coroutineContext = context + owner,
                    channelsConfig = plugin.channelsConfig
                )

                try {
                    webSocket.handle()
                    webSocket.flush()
                } catch (cause: Throwable) {
                    // Deliver a frame the session already queued, such as Close(TOO_BIG), while the connection is
                    // still usable, without waiting forever for a peer that stopped reading.
                    if (cause !is CancellationException && cause !is IOException) {
                        try {
                            withTimeoutOrNull(plugin.timeoutMillis.milliseconds) { webSocket.flush() }
                        } catch (flushCause: Exception) {
                            call.application.log.debug(flushCause) { "WebSocket flush failed after $cause; ignoring" }
                        }
                    }
                    webSocket.cancel("WebSocket is cancelled", cause)
                } finally {
                    webSocket.cancel()
                }
            }
        }
    }

    private fun HeadersBuilder.writeExtensions(): List<WebSocketExtension<*>> {
        if (!installExtensions) return emptyList()

        val requestedExtensions = call.request.header(HttpHeaders.SecWebSocketExtensions)
            ?.let { parseWebSocketExtensions(it) } ?: emptyList()

        val extensionsCandidates = plugin.extensionsConfig.build()
        val extensionHeaders = mutableListOf<WebSocketExtensionHeader>()
        val extensionsToUse = mutableListOf<WebSocketExtension<*>>()

        extensionsCandidates.forEach {
            val headers = it.serverNegotiation(requestedExtensions)
            if (headers.isEmpty()) return@forEach

            extensionsToUse.add(it)
            extensionHeaders.addAll(headers)
        }

        if (extensionHeaders.isNotEmpty()) {
            append(HttpHeaders.SecWebSocketExtensions, extensionHeaders.joinToString(","))
        }

        return extensionsToUse
    }

    public companion object {
        private val WebSocketHandlerCoroutineName = CoroutineName("raw-ws-handler")
    }
}

/**
 * The supervisor job that owns the WebSocket session: the parent of the raw session and the [DefaultWebSocketSession].
 */
internal val WebSocketSupervisorKey: AttributeKey<Job> = AttributeKey("WebSocketSupervisor")
