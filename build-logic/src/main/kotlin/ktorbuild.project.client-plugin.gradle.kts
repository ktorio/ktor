/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

import ktorbuild.internal.ktorBuild
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension

plugins {
    id("ktorbuild.project.library")
}

val kotlinSourceSets = extensions.getByType<KotlinMultiplatformExtension>().sourceSets
kotlinSourceSets.getByName("commonMain").dependencies {
    api(project(":ktor-client-core"))
}
kotlinSourceSets.getByName("commonTest").dependencies {
    implementation(project(":ktor-client-tests"))
}

if (ktorBuild.targets.hasJvm) {
    kotlinSourceSets.getByName("jvmTest").dependencies {
        runtimeOnly(project(":ktor-client-okhttp"))
        runtimeOnly(project(":ktor-client-apache"))
        runtimeOnly(project(":ktor-client-cio"))
        runtimeOnly(project(":ktor-client-android"))

        val jvmToolchain = ktorBuild.jvmTestToolchain.get()
        val java11 = JavaLanguageVersion.of(11)
        if (jvmToolchain.canCompileOrRun(java11)) {
            runtimeOnly(project(":ktor-client-java"))
        }
    }
}

if (ktorBuild.targets.hasJs) {
    kotlinSourceSets.getByName("jsTest").dependencies {
        runtimeOnly(project(":ktor-client-js"))
    }
}
