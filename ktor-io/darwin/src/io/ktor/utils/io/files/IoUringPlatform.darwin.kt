/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.utils.io.files

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.getenv

@OptIn(ExperimentalForeignApi::class)
private val driverOrNull: IoUringDriver? by lazy {
    val backend = AsyncFileBackend.parse(
        getenv(AsyncFileBackend.PROPERTY_NAME)?.toKString()
            ?: getenv("IO_KTOR_IO_FILES_BACKEND")?.toKString()
    )
    when (backend) {
        AsyncFileBackend.AUTO, AsyncFileBackend.KQUEUE -> runCatching {
            val probe = CInteropPollerDriver.createRing(8)
            CInteropPollerDriver.destroyRing(probe)
            CInteropPollerDriver
        }.getOrNull()

        AsyncFileBackend.IO_URING, AsyncFileBackend.EPOLL, AsyncFileBackend.NONE -> null
    }
}

internal actual fun ioUringDriverOrNull(): IoUringDriver? = driverOrNull
