/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.plugin

import io.ktor.plugin.features.*
import org.gradle.api.Project

internal fun Project.ktor(configure: KtorExtension.() -> Unit) {
    extensions.configure(KtorExtension::class.java, configure)
}
