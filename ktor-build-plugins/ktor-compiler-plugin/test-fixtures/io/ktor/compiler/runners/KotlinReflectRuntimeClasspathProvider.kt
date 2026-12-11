/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.compiler.runners

import org.jetbrains.kotlin.test.model.TestModule
import org.jetbrains.kotlin.test.services.RuntimeClasspathProvider
import org.jetbrains.kotlin.test.services.TestServices
import java.io.File

class KotlinReflectRuntimeClasspathProvider(testServices: TestServices) : RuntimeClasspathProvider(testServices) {
    override fun runtimeClassPaths(module: TestModule): List<File> = runCatching {
        val reflectLocation = Class.forName("kotlin.reflect.jvm.ReflectJvmMapping").protectionDomain.codeSource.location
        File(reflectLocation.toURI())
    }.getOrNull()?.let(::listOf) ?: emptyList()
}
