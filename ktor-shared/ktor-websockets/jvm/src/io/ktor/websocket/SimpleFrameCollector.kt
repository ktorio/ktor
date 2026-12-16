/*
 * Copyright 2014-2019 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.websocket

import io.ktor.util.*
import java.nio.*

public class SimpleFrameCollector {
    private var frameBytesLeft: Int = 0
    private var buffer: ByteBuffer? = null
    private val maskBuffer = ByteBuffer.allocate(4)

    public val hasRemaining: Boolean
        get() = frameBytesLeft > 0

    public fun start(length: Int, bb: ByteBuffer) {
        check(frameBytesLeft == 0) { "frameBytesLeft should be 0" }

        frameBytesLeft = length
        // The peer controls the length in the frame header.
        // Allocate storage only when the payload bytes arrive.
        buffer = ByteBuffer.allocate(0)

        handle(bb)
    }

    public fun handle(bb: ByteBuffer) {
        while (frameBytesLeft > 0 && bb.hasRemaining()) {
            val target = ensureCapacity(bb.remaining())
            frameBytesLeft -= bb.moveTo(target, frameBytesLeft)
        }
    }

    /** Makes sure that the buffer can accept [nextBytes] more bytes (but not more than [frameBytesLeft] more bytes). */
    private fun ensureCapacity(nextBytes: Int): ByteBuffer {
        val currentBuffer = buffer!!
        if (currentBuffer.remaining() >= nextBytes || currentBuffer.remaining() >= frameBytesLeft) {
            return currentBuffer
        }

        val fitFrameBytesLeft = currentBuffer.position() + frameBytesLeft
        val fitNextBytes = currentBuffer.position() + nextBytes

        // double capacity, but never add more than frameBytesLeft and always fit nextBytes
        val newCapacity = when {
            fitNextBytes > fitFrameBytesLeft -> fitFrameBytesLeft
            currentBuffer.capacity() * 2L > fitFrameBytesLeft -> fitFrameBytesLeft
            currentBuffer.capacity() * 2 < fitNextBytes -> fitNextBytes
            else -> currentBuffer.capacity() * 2
        }

        currentBuffer.flip()
        return ByteBuffer.allocate(newCapacity).put(currentBuffer).also { buffer = it }
    }

    public fun take(maskKey: Int?): ByteBuffer = buffer!!.run {
        flip()

        val view = slice()

        if (maskKey != null) {
            maskBuffer.clear()
            maskBuffer.asIntBuffer().put(maskKey)
            maskBuffer.clear()

            view.xor(maskBuffer)
        }

        buffer = null
        view.asReadOnlyBuffer()
    }
}
