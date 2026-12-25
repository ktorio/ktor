/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.plugins.sse

import io.ktor.sse.*
import io.ktor.utils.io.*

/**
 * Policy that controls how an SSE diagnostic buffer is captured while reading a stream.
 *
 * The buffer represents already processed data (no re-reading from the network).
 * It is intended for logging and error analysis when failures happen.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.sse.SSEBufferPolicy)
 */
public sealed interface SSEBufferPolicy {
    /**
     * Disable buffer capture.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.sse.SSEBufferPolicy.Off)
     */
    public data object Off : SSEBufferPolicy

    /**
     * Keep the last [count] completed SSE events in the diagnostic buffer.
     *
     * The session appends an event when it encounters an empty line (SSE event boundary).
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.sse.SSEBufferPolicy.LastEvents)
     */
    public data class LastEvents(val count: Int) : SSEBufferPolicy {
        init {
            require(count > 0) { "Count must be > 0" }
        }
    }

    /**
     * Keep the last [count] text lines of the stream in the buffer.
     * Includes blank lines that delimit SSE events, comment lines, etc.).
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.sse.SSEBufferPolicy.LastLines)
     */
    public data class LastLines(val count: Int) : SSEBufferPolicy {
        init {
            require(count > 0) { "Count must be > 0" }
        }
    }

    /**
     * Keep only the last completed event.
     * Shorthand for `LastEvents(1)`.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.sse.SSEBufferPolicy.LastEvent)
     */
    public data object LastEvent : SSEBufferPolicy

    /**
     * Keep everything that has been processed so far.
     *
     * Note: Use with care for long-lived streams.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.sse.SSEBufferPolicy.All)
     */
    public data object All : SSEBufferPolicy
}

internal fun SSEBufferPolicy.toBodyBuffer(): BodyBuffer = when (this) {
    is SSEBufferPolicy.Off -> BodyBuffer.Empty
    is SSEBufferPolicy.LastEvent -> BodyBuffer.Events(1)
    is SSEBufferPolicy.LastEvents -> BodyBuffer.Events(count)
    is SSEBufferPolicy.LastLines -> BodyBuffer.Lines(count)
    is SSEBufferPolicy.All -> BodyBuffer.Lines(Int.MAX_VALUE)
}

internal sealed interface BodyBuffer {
    fun appendLine(line: String) {}

    fun appendEvent(event: ServerSentEvent) {}

    fun toByteArray(): ByteArray = EMPTY

    /** Keeps the last [capacity] items. */
    abstract class Bounded<T>(private val capacity: Int) : BodyBuffer {
        private val items = ArrayDeque<T>()

        protected fun add(item: T) {
            if (items.size == capacity) {
                items.removeFirst()
            }
            items.addLast(item)
        }

        @OptIn(InternalAPI::class)
        override fun toByteArray(): ByteArray = items.joinToString(END_OF_LINE).encodeToByteArray()
    }

    class Events(capacity: Int) : Bounded<ServerSentEvent>(capacity) {
        override fun appendEvent(event: ServerSentEvent) {
            add(event)
        }
    }

    class Lines(capacity: Int) : Bounded<String>(capacity) {
        override fun appendLine(line: String) {
            add(line)
        }
    }

    object Empty : BodyBuffer
}

internal val EMPTY = ByteArray(0)
