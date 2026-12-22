/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.tests.websocket

import io.ktor.websocket.*
import java.nio.ByteBuffer
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals

class SimpleFrameCollectorTest {

    @Test
    fun `masked payloads of every length are unmasked byte by byte`() {
        val random = Random(42)
        val maskKey = 0x1A2B3C4D
        val maskBytes = ByteBuffer.allocate(Int.SIZE_BYTES).putInt(maskKey).array()

        for (length in 0..MAX_LENGTH) {
            val payload = random.nextBytes(length)
            val masked = ByteArray(length) { (payload[it].toInt() xor maskBytes[it % maskBytes.size].toInt()).toByte() }
            val prefixed = byteArrayOf(PREFIX_BYTE) + masked
            val source = ByteBuffer.wrap(prefixed).apply { position(1) }
            val collector = SimpleFrameCollector()

            collector.start(length, source)
            val unmasked = collector.take(maskKey)

            val actual = ByteArray(unmasked.remaining()).also { unmasked.get(it) }
            assertContentEquals(payload, actual, "Payload of $length bytes")
        }
    }

    private companion object {
        private const val MAX_LENGTH = 40
        private const val PREFIX_BYTE: Byte = 0x7F
    }
}
