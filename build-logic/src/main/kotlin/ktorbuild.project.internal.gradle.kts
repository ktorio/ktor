/*
 * Copyright 2014-2024 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension

plugins {
    id("ktorbuild.kmp")
}

// Disable explicit API by default for internal projects
extensions.getByType<KotlinMultiplatformExtension>().explicitApi = null
