/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.engine.apache5

import kotlinx.coroutines.*
import org.apache.hc.client5.http.protocol.HttpClientContext
import org.apache.hc.core5.http.protocol.HttpContext
import org.apache.hc.core5.util.Timeout
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

private const val SOCKET_TIMEOUT_WATCHDOG_ATTRIBUTE = "io.ktor.client.engine.apache5.socket-timeout-watchdog"

/**
 * Enforces the socket timeout of a single exchange as the maximum inactivity between two data packets.
 *
 * Apache applies [org.apache.hc.client5.http.config.RequestConfig.getResponseTimeout] to the socket only for HTTP/1.1.
 * An HTTP/2 connection multiplexes many exchanges, and a socket timeout on it fails all of them,
 * so the timeout is tracked per exchange and fires [onTimeout] for that exchange only.
 *
 * The watchdog starts when Apache begins sending the request over a ready connection,
 * so time spent leasing or connecting isn't counted.
 */
internal class SocketTimeoutWatchdog(
    scope: CoroutineScope,
    private val onTimeout: () -> Unit,
) {
    @Volatile
    private var lastActivity = TimeSource.Monotonic.markNow()

    @Volatile
    private var timeout = Duration.ZERO

    private val job = scope.launch(CoroutineName("apache-socket-timeout"), start = CoroutineStart.LAZY) { watch() }

    fun start(timeout: Timeout?) {
        onActivity()
        if (timeout == null || timeout.isDisabled) return
        this.timeout = timeout.toMilliseconds().milliseconds
        job.start()
    }

    fun onActivity() {
        lastActivity = TimeSource.Monotonic.markNow()
    }

    fun stop() {
        job.cancel()
    }

    private suspend fun watch() {
        while (true) {
            val remaining = timeout - lastActivity.elapsedNow()
            if (remaining <= Duration.ZERO) break
            delay(remaining)
        }
        onTimeout()
    }

    fun attachTo(context: HttpContext) {
        context.setAttribute(SOCKET_TIMEOUT_WATCHDOG_ATTRIBUTE, this)
    }

    companion object {
        fun startFor(context: HttpContext) {
            val watchdog = context.getAttribute(SOCKET_TIMEOUT_WATCHDOG_ATTRIBUTE) as? SocketTimeoutWatchdog ?: return
            watchdog.start(HttpClientContext.castOrCreate(context).requestConfigOrDefault.responseTimeout)
        }
    }
}
