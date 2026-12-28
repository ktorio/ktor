/*
* Copyright 2014-2021 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
*/

package io.ktor.util

import io.ktor.utils.io.core.*
import kotlinx.io.asInputStream
import java.io.*

/**
 * Convert io.ktor.utils.io [Input] to java [InputStream]
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.util.asStream)
 */
@Deprecated("Use asInputStream", replaceWith = ReplaceWith("asInputStream()", "kotlinx.io.asInputStream"))
public fun Input.asStream(): InputStream = asInputStream()
