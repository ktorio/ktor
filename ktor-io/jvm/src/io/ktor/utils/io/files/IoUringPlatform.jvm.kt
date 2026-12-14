/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.utils.io.files

private val ioUringDriver: IoUringDriver? by lazy { probeDriver(JniIoUringDriver) }
private val pollerDriver: IoUringDriver? by lazy { probeDriver(JniPollerDriver) }

internal actual fun ioUringDriverOrNull(): IoUringDriver? {
    val backend = AsyncFileBackend.parse(configuredBackend())
    val linux = System.getProperty("os.name")?.startsWith("Linux", ignoreCase = true) == true
    val darwin = System.getProperty("os.name")?.let {
        it.startsWith("Mac", ignoreCase = true) || it.startsWith("Darwin", ignoreCase = true)
    } == true
    return when (backend) {
        AsyncFileBackend.AUTO -> when {
            linux && ioUringEnabled() -> ioUringDriver ?: pollerDriver
            linux -> pollerDriver
            darwin -> pollerDriver
            else -> null
        }

        AsyncFileBackend.IO_URING -> if (linux && ioUringEnabled()) ioUringDriver else null

        AsyncFileBackend.EPOLL -> if (linux) pollerDriver else null

        AsyncFileBackend.KQUEUE -> if (darwin) pollerDriver else null

        AsyncFileBackend.NONE -> null
    }
}

internal actual fun ioUringAvailableProcessors(): Int = Runtime.getRuntime().availableProcessors()

internal actual fun startPollerThread(name: String, block: () -> Unit) {
    Thread(block, name).apply {
        isDaemon = true
        start()
    }
}

private fun ioUringEnabled(): Boolean = try {
    val configuredValue = System.getProperty("io.ktor.io.uring.enabled")
        ?: System.getenv("io.ktor.io.uring.enabled")
        ?: System.getenv("IO_KTOR_IO_URING_ENABLED")
    !configuredValue.equals("false", ignoreCase = true)
} catch (_: SecurityException) {
    false
}

private fun configuredBackend(): String? = try {
    System.getProperty(AsyncFileBackend.PROPERTY_NAME)
        ?: System.getenv(AsyncFileBackend.PROPERTY_NAME)
        ?: System.getenv("IO_KTOR_IO_FILES_BACKEND")
} catch (_: SecurityException) {
    null
}

private fun probeDriver(driver: IoUringDriver): IoUringDriver? {
    if (!NativeLibraryLoader.load()) return null
    return runCatching {
        val probe = driver.createRing(8)
        driver.destroyRing(probe)
        driver
    }.getOrNull()
}
