/*
 * Copyright 2014-2025 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension

plugins {
    id("ktorbuild.project.library")
}

val kotlinSourceSets = extensions.getByType<KotlinMultiplatformExtension>().sourceSets
kotlinSourceSets.getByName("commonMain").dependencies {
    api(project(":ktor-server-core"))
}
kotlinSourceSets.getByName("commonTest").dependencies {
    implementation(project(":ktor-server-test-base"))
}
