/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.plugin.internal

import org.gradle.api.Project
import org.gradle.api.plugins.JavaApplication

internal val Project.application: JavaApplication
    get() = extensions.getByType(JavaApplication::class.java)

internal fun Project.application(configure: JavaApplication.() -> Unit) {
    extensions.configure(JavaApplication::class.java, configure)
}
