/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.jetty.jakarta

import io.ktor.server.application.*
import io.ktor.server.http.*
import io.ktor.utils.io.*
import org.eclipse.jetty.http.HttpHeader
import org.eclipse.jetty.http.HttpVersion
import org.eclipse.jetty.io.AbstractEndPoint
import org.eclipse.jetty.io.Connection
import org.eclipse.jetty.server.Request
import org.eclipse.jetty.util.BufferUtil
import org.eclipse.jetty.util.Callback
import java.io.IOException
import java.util.concurrent.CancellationException

/**
 * Reports a client that goes away mid-call to the [HttpRequestCloseHandlerKey] handler that
 * [HttpRequestLifecycle] installs.
 *
 * Jetty reports an HTTP/2 stream reset or a failed connection through [Request.addFailureListener].
 * An HTTP/1.x connection is not read while its request is handled, so a client closing its socket
 * goes unseen until a write fails. Once the request body is consumed, [watch] makes the endpoint
 * read-interested: end-of-stream is the close, and a byte of a pipelined request is handed back
 * to the connection.
 */
@OptIn(InternalAPI::class)
internal class JettyDisconnectWatch(request: Request) : Callback {
    private enum class State { IDLE, ARMED, DONE }

    private val connection: Connection = request.connectionMetaData.connection
    private val endPoint: AbstractEndPoint? = (connection.endPoint as? AbstractEndPoint)?.takeIf {
        connection is Connection.UpgradeTo && request.connectionMetaData.httpVersion.let {
            it == HttpVersion.HTTP_1_1 || it == HttpVersion.HTTP_1_0
        }
    }
    private val bodiless: Boolean = !request.headers.contains(HttpHeader.TRANSFER_ENCODING) &&
        request.headers.getLongField(HttpHeader.CONTENT_LENGTH) <= 0

    @Volatile
    private var call: JettyApplicationCall? = null

    // Guarded by this.
    private var state = State.IDLE

    fun start(call: JettyApplicationCall) {
        this.call = call
        call.disconnectWatch = this
        if (bodiless) watch()
    }

    fun closed() {
        call?.attributes?.getOrNull(HttpRequestCloseHandlerKey)?.invoke()
    }

    /**
     * Starts reading the connection for end-of-stream. Only valid once the request body is consumed:
     * whatever the endpoint yields from then on belongs to the next request.
     */
    fun watch() {
        val endPoint = endPoint ?: return
        synchronized(this) {
            if (state != State.IDLE) return
            state = State.ARMED
            if (!endPoint.tryFillInterested(this)) state = State.DONE
        }
    }

    /**
     * Stops reading. Must precede completing the request callback: Jetty aborts a connection that is
     * still read-interested when its request completes.
     */
    fun stop() {
        synchronized(this) {
            val armed = state == State.ARMED
            state = State.DONE
            if (armed) endPoint?.fillInterest?.onFail(Stopped)
        }
    }

    override fun succeeded() {
        val endPoint = endPoint ?: return
        val endOfStream = synchronized(this) {
            if (state != State.ARMED) return
            val buffer = BufferUtil.allocate(1)
            val filled = try {
                endPoint.fill(buffer)
            } catch (_: IOException) {
                -1
            }
            when {
                filled < 0 -> {
                    state = State.DONE
                    true
                }

                filled == 0 -> {
                    if (!endPoint.tryFillInterested(this)) state = State.DONE
                    false
                }

                else -> {
                    state = State.DONE
                    (connection as Connection.UpgradeTo).onUpgradeTo(buffer)
                    false
                }
            }
        }
        if (endOfStream) closed()
    }

    override fun failed(x: Throwable?) {
        val armed = synchronized(this) {
            val armed = state == State.ARMED
            state = State.DONE
            armed
        }
        if (armed) closed()
    }

    private companion object {
        val Stopped = CancellationException("Jetty disconnect watch stopped")
    }
}
