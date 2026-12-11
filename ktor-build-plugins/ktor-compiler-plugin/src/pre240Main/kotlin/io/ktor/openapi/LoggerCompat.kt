/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.openapi

import org.jetbrains.kotlin.cli.common.messages.CompilerMessageLocation
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.config.CommonConfigurationKeys
import org.jetbrains.kotlin.config.CompilerConfiguration

internal actual fun CompilerConfiguration.reportLogCompat(
    message: String,
    location: CompilerMessageLocation?,
) {
    getNotNull(CommonConfigurationKeys.MESSAGE_COLLECTOR_KEY)
        .report(CompilerMessageSeverity.LOGGING, message, location)
}
