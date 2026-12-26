/*
 * Copyright 2014-2022 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.utils

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.slf4j.*
import kotlin.coroutines.*

internal actual suspend fun currentMDCContext(): CoroutineContext =
    currentCoroutineContext()[MDCContext] ?: EmptyCoroutineContext
