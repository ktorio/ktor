/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.openapi.fir

import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.packageFqName
import org.jetbrains.kotlin.text

internal actual fun CheckerContext.openApiFileData(): OpenApiFileData? {
    val file = containingFileSymbol ?: return null
    val text = file.source?.text?.toString() ?: return null
    return OpenApiFileData(text, file.packageFqName)
}
