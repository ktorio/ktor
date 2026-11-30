/*
 * Copyright 2014-2025 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.http

import io.ktor.server.application.*
import io.ktor.server.application.hooks.*
import io.ktor.util.*
import io.ktor.utils.io.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive

/**
 * Configuration for the [HttpRequestLifecycle] plugin.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.http.HttpRequestLifecycleConfig)
 */
public class HttpRequestLifecycleConfig internal constructor() {
    /**
     * When `true`, cancels the call coroutine context when the engine detects a client disconnect or stream reset.
     * When `false` (default), request processing continues even if the connection is closed.
     *
     * **When to use this property: **
     * - Set to `true` for long-running or resource-intensive requests where you want to stop processing
     *   immediately when the client disconnects (e.g., streaming, batch processing, heavy computations)
     * - Keep as `false` (default) for short requests, or when you need to complete processing regardless
     *   of client connection status (e.g., important side effects, database transactions)
     *
     * Example:
     * ```kotlin
     * install(HttpRequestLifecycle) {
     *     cancelCallOnClose = true
     * }
     * ```
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.http.HttpRequestLifecycleConfig.cancelCallOnClose)
     */
    public var cancelCallOnClose: Boolean = false
}

/**
 * Internal attribute key for storing the connection close handler callback.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.http.HttpRequestCloseHandlerKey)
 */
@InternalAPI
public val HttpRequestCloseHandlerKey: AttributeKey<() -> Unit> = AttributeKey<() -> Unit>("HttpRequestCloseHandler")

/**
 * An engine signal that completes when the engine detects a disconnect or stream reset.
 * It can complete before [HttpRequestLifecycle] registers the call's close handler.
 */
@InternalAPI
public val HttpRequestCloseSignalKey: AttributeKey<Deferred<Unit>> = AttributeKey("HttpRequestCloseSignal")

/**
 * A plugin that manages the HTTP request lifecycle, particularly handling client disconnections.
 *
 * The [HttpRequestLifecycle] plugin allows you to detect and respond to client connection closures
 * during request processing. When configured with [HttpRequestLifecycleConfig.cancelCallOnClose] set to `true`,
 * the plugin will automatically cancel the request handling coroutine if the client disconnects,
 * preventing unnecessary processing and freeing up resources.
 *
 * Remember, when the coroutine context is canceled, the next suspension point will throw [CancellationException], but until
 * that moment it doesn't stop any blocking operations, so call `call.coroutineContext.ensureActive` if needed.
 *
 * CIO and Netty support disconnect cancellation. Jetty Jakarta cancels calls when Jetty reports a transport disconnect,
 * including HTTP/2 stream resets. On HTTP/1.x, a client can close its sending side and still wait for the response.
 * A TCP end-of-stream alone does not cancel the call. Jetty may detect a connection failure only while reading
 * the request body or writing the response, or when the connection times out. This can leave a suspended handler
 * running if it has an unread body or if a pipelined request is waiting on the same connection.
 *
 * This is particularly useful for:
 * - Long-running requests where the client may disconnect before completion
 * - Streaming responses where detecting disconnection allows early cleanup
 * - Resource-intensive operations that should be canceled when the client is no longer waiting
 *
 * ## Example
 *
 * ```kotlin
 * install(HttpRequestLifecycle) {
 *     cancelCallOnClose = true
 * }
 *
 * routing {
 *     get("/long-process") {
 *         try {
 *             // Long-running operation
 *             repeat(100) {
 *                  // throws an exception if the client disconnects during processing
 *                  call.coroutineContext.ensureActive()
 *                  // Process more data...
 *                  logger.info("Very important work.")
 *             }
 *             call.respond("Completed")
 *         } catch (e: CancellationException) {
 *             // Handle client disconnected, clean up resources
 *         }
 *     }
 * }
 * ```
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.http.HttpRequestLifecycle)
 */
@OptIn(InternalAPI::class)
public val HttpRequestLifecycle: RouteScopedPlugin<HttpRequestLifecycleConfig> = createRouteScopedPlugin(
    name = "HttpRequestLifecycle",
    createConfiguration = ::HttpRequestLifecycleConfig
) {
    on(CallSetup) { call ->
        if (
            !this@createRouteScopedPlugin.pluginConfig.cancelCallOnClose ||
            call.attributes.contains(HttpRequestCloseHandlerKey)
        ) {
            return@on
        }
        val closeHandler: () -> Unit = {
            val cause = CancellationException(
                "Call context was cancelled by `HttpRequestLifecycle` plugin",
                ConnectionClosedException()
            )
            call.coroutineContext.cancel(cause)
        }
        call.attributes.put(HttpRequestCloseHandlerKey, closeHandler)
        call.attributes.getOrNull(HttpRequestCloseSignalKey)?.let { signal ->
            signal.invokeOnCompletion { cause ->
                if (cause == null) closeHandler()
            }
            call.coroutineContext.ensureActive()
        }
    }
}
