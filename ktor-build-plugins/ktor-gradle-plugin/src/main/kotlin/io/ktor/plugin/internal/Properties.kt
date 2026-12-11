/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.plugin.internal

import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider

internal fun <T : Any> Property<T>.finalizedOnRead(): Property<T> = apply { finalizeValueOnRead() }

internal fun Provider<String>.toBoolean(): Provider<Boolean> = map { it.toBoolean() }.orElse(false)
