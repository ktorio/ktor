/*
 * Copyright 2014-2025 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

plugins {
    `kotlin-dsl`
}

dependencies {
    implementation(libs.kotlin.gradlePlugin)
    implementation(libs.kotlin.serialization)
    implementation(libs.kotlinx.atomicfu.gradlePlugin)
    implementation(libs.dokka.gradlePlugin)
    implementation(libs.develocity)
    implementation(libs.gradleDoctor)
    implementation(libs.kotlinter)
    implementation(libs.mavenPublishing)
    implementation(libs.android.gradlePlugin)

    // A hack to make version catalogs accessible from buildSrc sources
    // https://github.com/gradle/gradle/issues/15383#issuecomment-779893192
    implementation(files(libs.javaClass.superclass.protectionDomain.codeSource.location))
}

// Should be synced with gradle/gradle-daemon-jvm.properties
kotlin {
    jvmToolchain(21)

    compilerOptions {
        allWarningsAsErrors = providers.gradleProperty("ktorbuild.kotlinVersion").map { false }.orElse(true)
        freeCompilerArgs.add("-Xcontext-parameters")
        freeCompilerArgs.add("-Xuse-fir-lt=false")
    }
}

val kotlinVersion = providers.gradleProperty("ktorbuild.kotlinVersion").orElse(libs.versions.kotlin).get()
if (kotlinVersion == "2.5.0") {
    sourceSets.main {
        kotlin.exclude("**/TrackedKotlinHierarchyKgp23.kt")
        kotlin.srcDir("src/kotlin25/kotlin")
    }
}

// KGP 2.5 has a different hierarchy-builder interface than the root KGP 2.3.21 build.

tasks.validatePlugins {
    enableStricterValidation = true
}
