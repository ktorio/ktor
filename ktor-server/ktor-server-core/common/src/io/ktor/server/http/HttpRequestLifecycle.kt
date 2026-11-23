/*
 * Copyright 2014-2025 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.http

import io.ktor.server.application.*
import io.ktor.server.application.hooks.*
import io.ktor.util.*
import io.ktor.utils.io.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel

/**
 * Configuration for the [HttpRequestLifecycle] plugin.
 */
public class HttpRequestLifecycleConfig internal constructor() {
    /**
     * When `true`, cancels the call coroutine context if the other peer resets the client connection.
     * When `false` (default), request processing continues even if the connection is closed.
     */
    public var cancelCallOnClose: Boolean = false
}

/**
 * Internal attribute key for storing the connection close handler callback.
 */
@InternalAPI
public val HttpRequestCloseHandlerKey: AttributeKey<() -> Unit> = AttributeKey("HttpRequestCloseHandler")

/**
 * A plugin that manages the HTTP request lifecycle, particularly handling client disconnections.
 *
 * When [HttpRequestLifecycleConfig.cancelCallOnClose] is set to `true`, the plugin cancels the request
 * handling coroutine if the client disconnects.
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
        call.attributes.put(HttpRequestCloseHandlerKey) {
            val cause = CancellationException(
                "Call context was cancelled by `HttpRequestLifecycle` plugin",
                ConnectionClosedException()
            )
            call.coroutineContext.cancel(cause)
        }
    }
}
