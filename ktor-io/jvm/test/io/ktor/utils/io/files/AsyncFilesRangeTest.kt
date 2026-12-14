/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.utils.io.files

import io.ktor.test.runTest
import io.ktor.utils.io.*
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith

@OptIn(ExperimentalKtorApi::class, InternalAPI::class)
class AsyncFilesRangeTest {

    @Test
    fun `reads requested file ranges`() = runTest {
        withFile(ByteArray(13) { it.toByte() }) { path, expected ->
            val ranges = listOf(
                0L..3L,
                3L..7L,
                5L..Long.MAX_VALUE,
                expected.size.toLong()..Long.MAX_VALUE,
                4L..3L
            )

            for (range in ranges) {
                val actual = SystemFileSystem.byteReadChannel(path, range).readBuffer().readByteArray()
                val expectedRange = if (range.isEmpty() || range.first >= expected.size) {
                    byteArrayOf()
                } else {
                    val endExclusive = minOf(range.last, expected.lastIndex.toLong()) + 1
                    expected.copyOfRange(range.first.toInt(), endExclusive.toInt())
                }
                assertContentEquals(expectedRange, actual, "Unexpected contents for range $range")
            }
        }
    }

    @Test
    fun `rejects negative file range start`() = runTest {
        withFile(byteArrayOf(1, 2, 3)) { path, _ ->
            assertFailsWith<IllegalArgumentException> {
                SystemFileSystem.byteReadChannel(path, -1L..1L)
            }
        }
    }

    private suspend fun withFile(content: ByteArray, block: suspend (Path, ByteArray) -> Unit) {
        val file = Files.createTempFile("ktor-async-file-range", ".bin")
        val path = Path(file.toString())
        try {
            SystemFileSystem.sink(path).buffered().use { it.write(content) }
            block(path, content)
        } finally {
            Files.deleteIfExists(file)
        }
    }
}
