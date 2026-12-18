/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.openapi

import org.jetbrains.kotlin.cli.common.messages.CompilerMessageLocation
import org.jetbrains.kotlin.cli.reportLog
import org.jetbrains.kotlin.config.CompilerConfiguration

internal actual fun CompilerConfiguration.reportLogCompat(
    message: String,
    location: CompilerMessageLocation?,
) {
    reportLog(message, location)
}
