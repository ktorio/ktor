/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.utils.io.files

import io.ktor.test.*
import io.ktor.utils.io.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.yield
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.files.SystemTemporaryDirectory
import kotlinx.io.readByteArray
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertIs
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

@OptIn(ExperimentalKtorApi::class)
class KqueueFilePollerTest {
    @Test
    fun `kqueue reads large files and handles cancellation`() = runTest {
        if (ioUringDriverOrNull() !== CInteropPollerDriver) return@runTest

        val content = Random(42).nextBytes(1024 * 1024)
        withFile(content) { path ->
            val channel = SystemFileSystem.byteReadChannel(path)
            assertIs<IoUringByteReadChannel>(channel)
            channel.awaitContent(content.size)
            assertContentEquals(content, channel.readBuffer().readByteArray())

            val cancelledChannel = SystemFileSystem.byteReadChannel(path)
            val reader = async(Dispatchers.Default) {
                runCatching { cancelledChannel.awaitContent(content.size) }
            }
            yield()
            cancelledChannel.cancel()
            reader.cancel()
            runCatching { reader.await() }

            val nextChannel = SystemFileSystem.byteReadChannel(path)
            nextChannel.awaitContent(content.size)
            assertContentEquals(content, nextChannel.readBuffer().readByteArray())
        }
    }

    private suspend fun withFile(content: ByteArray, block: suspend (Path) -> Unit) {
        val path = temporaryPath()
        try {
            SystemFileSystem.sink(path).buffered().use { it.write(content) }
            block(path)
        } finally {
            runCatching { SystemFileSystem.delete(path, mustExist = false) }
        }
    }

    @OptIn(ExperimentalUuidApi::class)
    private fun temporaryPath(): Path = Path(SystemTemporaryDirectory, "ktor-file-poller-${Uuid.random()}")
}
