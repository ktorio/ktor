/*
 * Copyright 2014-2024 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.plugins.websocket

import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.util.reflect.*
import io.ktor.utils.io.InternalAPI
import io.ktor.websocket.*
import kotlinx.coroutines.*

/**
 * Installs the [WebSockets] plugin using the [config] as configuration.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.websocket.WebSockets)
 */
@Suppress("FunctionName")
public fun HttpClientConfig<*>.WebSockets(config: WebSockets.Config.() -> Unit) {
    install(WebSockets) {
        config()
    }
}

/**
 * Opens a [DefaultClientWebSocketSession].
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.websocket.webSocketSession)
 */
public suspend fun HttpClient.webSocketSession(
    block: HttpRequestBuilder.() -> Unit
): DefaultClientWebSocketSession {
    plugin(WebSockets)
    @OptIn(InternalAPI::class)
    return openWebSocketSession(typeInfo<DefaultClientWebSocketSession>()) {
        url {
            protocol = URLProtocol.WS
            port = protocol.defaultPort
        }
        block()
    }
}

@InternalAPI
public suspend fun <T : WebSocketSession> HttpClient.openWebSocketSession(
    sessionType: TypeInfo,
    block: HttpRequestBuilder.() -> Unit
): T {
    val sessionDeferred = CompletableDeferred<T>()
    val builder = HttpRequestBuilder().apply(block)

    @Suppress("SuspendFunctionOnCoroutineScope")
    val owner = launch {
        try {
            supervisorScope {
                builder.executionContext = coroutineContext.job
                builder.attributes.put(WebSocketSupervisorKey, coroutineContext.job)
                HttpStatement(builder, this@openWebSocketSession).execute { response ->
                    val session = response.body<T>(sessionType)
                    val sessionCompleted = CompletableDeferred<Unit>()
                    sessionDeferred.complete(session)
                    session.outgoing.invokeOnClose {
                        if (it != null) {
                            sessionCompleted.completeExceptionally(it)
                        } else {
                            sessionCompleted.complete(Unit)
                        }
                    }
                    sessionCompleted.await()
                }
            }
        } catch (cause: Throwable) {
            sessionDeferred.completeExceptionally(cause)
        }
    }

    return try {
        sessionDeferred.await()
    } catch (cause: CancellationException) {
        owner.cancel(cause)
        throw cause
    }
}

/**
 * Opens a [DefaultClientWebSocketSession].
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.websocket.webSocketSession)
 */
public suspend fun HttpClient.webSocketSession(
    method: HttpMethod = HttpMethod.Get,
    host: String? = null,
    port: Int? = null,
    path: String? = null,
    block: HttpRequestBuilder.() -> Unit = {}
): DefaultClientWebSocketSession = webSocketSession {
    this.method = method
    url("ws", host, port, path)
    block()
}

/**
 * Opens a [DefaultClientWebSocketSession].
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.websocket.webSocketSession)
 */
public suspend fun HttpClient.webSocketSession(
    urlString: String,
    block: HttpRequestBuilder.() -> Unit = {}
): DefaultClientWebSocketSession = webSocketSession {
    url.takeFrom(urlString)
    block()
}

/**
 * Opens a [block] with [DefaultClientWebSocketSession].
 *
 * The session is closed after [block] and all its child coroutines complete.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.websocket.webSocket)
 */
public suspend fun HttpClient.webSocket(
    request: HttpRequestBuilder.() -> Unit,
    block: suspend DefaultClientWebSocketSession.() -> Unit
) {
    plugin(WebSockets)

    // Owns the session. Failures of the HTTP call and the session must not cancel the user block.
    supervisorScope {
        val owner = coroutineContext.job
        val statement = this@webSocket.prepareRequest {
            url {
                protocol = URLProtocol.WS
            }
            executionContext = owner
            attributes.put(WebSocketSupervisorKey, owner)
            request()
        }

        statement.body<DefaultClientWebSocketSession, Unit> { webSocketSession ->
            try {
                // wait for block's child coroutines before closing
                coroutineScope {
                    // user-provided block runs in a launch so that we can ignore and not rethrow if it cancels itself
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        val scopedSession = DefaultClientWebSocketSession(
                            call = webSocketSession.call,
                            delegate = webSocketSession,
                            coroutineContext = currentCoroutineContext(),
                        )
                        block(scopedSession)
                    }
                }
            } finally {
                webSocketSession.close()
                webSocketSession.incoming.cancel()
            }
        }
    }
}

/**
 * Opens a [block] with [DefaultClientWebSocketSession].
 *
 * The session is closed after [block] and all its child coroutines complete.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.websocket.webSocket)
 */
public suspend fun HttpClient.webSocket(
    method: HttpMethod = HttpMethod.Get,
    host: String? = null,
    port: Int? = null,
    path: String? = null,
    request: HttpRequestBuilder.() -> Unit = {},
    block: suspend DefaultClientWebSocketSession.() -> Unit
) {
    webSocket(
        {
            this.method = method
            url("ws", host, port, path)
            request()
        },
        block
    )
}

/**
 * Opens a [block] with [DefaultClientWebSocketSession].
 *
 * The session is closed after [block] and all its child coroutines complete.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.websocket.webSocket)
 */
public suspend fun HttpClient.webSocket(
    urlString: String,
    request: HttpRequestBuilder.() -> Unit = {},
    block: suspend DefaultClientWebSocketSession.() -> Unit
) {
    webSocket(
        HttpMethod.Get,
        null,
        null,
        null,
        {
            url.protocol = URLProtocol.WS
            url.port = port

            url.takeFrom(urlString)
            request()
        },
        block
    )
}

/**
 * Opens a [block] with [DefaultClientWebSocketSession].
 *
 * The session is closed after [block] and all its child coroutines complete.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.websocket.ws)
 */
public suspend fun HttpClient.ws(
    method: HttpMethod = HttpMethod.Get,
    host: String? = null,
    port: Int? = null,
    path: String? = null,
    request: HttpRequestBuilder.() -> Unit = {},
    block: suspend DefaultClientWebSocketSession.() -> Unit
): Unit = webSocket(method, host, port, path, request, block)

/**
 * Opens a [block] with [DefaultClientWebSocketSession].
 *
 * The session is closed after [block] and all its child coroutines complete.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.websocket.ws)
 */
public suspend fun HttpClient.ws(
    request: HttpRequestBuilder.() -> Unit,
    block: suspend DefaultClientWebSocketSession.() -> Unit
): Unit = webSocket(request, block)

/**
 * Opens a [block] with [DefaultClientWebSocketSession].
 *
 * The session is closed after [block] and all its child coroutines complete.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.websocket.ws)
 */
public suspend fun HttpClient.ws(
    urlString: String,
    request: HttpRequestBuilder.() -> Unit = {},
    block: suspend DefaultClientWebSocketSession.() -> Unit
): Unit = webSocket(urlString, request, block)

/**
 * Opens a [block] with secure [DefaultClientWebSocketSession].
 *
 * The session is closed after [block] and all its child coroutines complete.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.websocket.wss)
 */
public suspend fun HttpClient.wss(
    request: HttpRequestBuilder.() -> Unit,
    block: suspend DefaultClientWebSocketSession.() -> Unit
): Unit = webSocket(
    {
        url.protocol = URLProtocol.WSS
        url.port = url.protocol.defaultPort
        request()
    },
    block = block
)

/**
 * Opens a [block] with secure [DefaultClientWebSocketSession].
 *
 * The session is closed after [block] and all its child coroutines complete.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.websocket.wss)
 */
public suspend fun HttpClient.wss(
    urlString: String,
    request: HttpRequestBuilder.() -> Unit = {},
    block: suspend DefaultClientWebSocketSession.() -> Unit
): Unit = wss(
    {
        url.takeFrom(urlString)
        request()
    },
    block = block
)

/**
 * Opens a [block] with secure [DefaultClientWebSocketSession].
 *
 * The session is closed after [block] and all its child coroutines complete.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.websocket.wss)
 */
public suspend fun HttpClient.wss(
    method: HttpMethod = HttpMethod.Get,
    host: String? = null,
    port: Int? = null,
    path: String? = null,
    request: HttpRequestBuilder.() -> Unit = {},
    block: suspend DefaultClientWebSocketSession.() -> Unit
): Unit = webSocket(
    method,
    host,
    port,
    path,
    request = {
        url.protocol = URLProtocol.WSS
        if (port != null) url.port = port

        request()
    },
    block = block
)
