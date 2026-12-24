/*
 * Copyright 2014-2025 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.request

@PublishedApi
internal actual val DEFAULT_FORM_FIELD_LIMIT: Long
    get() = 50 * 1024 * 1024L

internal actual val DEFAULT_MAX_BUFFERED_REQUEST_BODY_SIZE: Long
    get() = 50 * 1024 * 1024L

internal actual val DEFAULT_MAX_CONCURRENT_BUFFERED_RECEIVES: Int
    get() = 256
