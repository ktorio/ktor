/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.utils

import kotlin.coroutines.*

/**
 * Returns the `MDCContext` element of the current coroutine context, or an empty context if there is none.
 */
internal expect suspend fun currentMDCContext(): CoroutineContext
