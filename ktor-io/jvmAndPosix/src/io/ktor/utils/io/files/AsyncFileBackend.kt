/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.utils.io.files

internal enum class AsyncFileBackend {
    AUTO,
    IO_URING,
    EPOLL,
    KQUEUE,
    NONE;

    companion object {
        const val PROPERTY_NAME: String = "io.ktor.io.files.backend"

        fun parse(value: String?): AsyncFileBackend = value?.let { configuredValue ->
            entries.firstOrNull { it.name.equals(configuredValue, ignoreCase = true) }
                ?: throw IllegalArgumentException(
                    "Unknown async file backend '$configuredValue'. Expected auto, io_uring, epoll, kqueue, or none."
                )
        } ?: AUTO
    }
}
