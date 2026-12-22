/*
 * Copyright 2014-2019 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

@file:JvmMultifileClass
@file:JvmName("UtilsKt")

package io.ktor.websocket

import java.nio.*

private const val WORD_SIZE_BYTES = Long.SIZE_BYTES

internal fun ByteBuffer.xor(other: ByteBuffer) {
    val bb = slice()
    val mask = other.slice()
    val maskSize = mask.remaining()
    val length = bb.remaining()

    var index = 0
    if (maskSize > 0 && WORD_SIZE_BYTES % maskSize == 0) {
        val maskWord = repeatedMaskWord(mask, bb.order())
        val wordsEnd = length - length % WORD_SIZE_BYTES
        while (index < wordsEnd) {
            bb.putLong(index, bb.getLong(index) xor maskWord)
            index += WORD_SIZE_BYTES
        }
    }

    while (index < length) {
        bb.put(index, bb.get(index) xor mask[index % maskSize])
        index++
    }
}

private fun repeatedMaskWord(mask: ByteBuffer, order: ByteOrder): Long {
    val word = ByteBuffer.allocate(WORD_SIZE_BYTES).order(order)
    while (word.hasRemaining()) {
        word.put(mask.duplicate())
    }
    return word.getLong(0)
}

internal actual val OUTGOING_CHANNEL_CAPACITY: Int?
    get() = System.getProperty("io.ktor.websocket.outgoingChannelCapacity")?.toInt()
