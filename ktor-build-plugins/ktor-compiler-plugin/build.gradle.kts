/*
 * Copyright 2014-2025 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

import org.gradle.api.tasks.testing.Test
import org.jmailen.gradle.kotlinter.tasks.FormatTask
import org.jmailen.gradle.kotlinter.tasks.LintTask

plugins {
    kotlin("multiplatform")
    kotlin("plugin.serialization")
    pluginDevKit("compiler-plugin")
    id("ktorbuild.base")
    id("ktorbuild.codestyle")
    id("ktorbuild.publish")
}

description = "Ktor Compiler Plugin"

tasks.withType<FormatTask>().configureEach {
    exclude("**/BuildConfig.kt")
    exclude("**/generated/**")
}

tasks.withType<LintTask>().configureEach {
    exclude("**/BuildConfig.kt")
    exclude("**/generated/**")
}

kotlin {
    jvmToolchain(11)
    compilerOptions {
        freeCompilerArgs.add("-Xcontext-parameters")
    }

    sourceSets {
        commonMain {
            kotlin.setSrcDirs(listOf("src"))
            kotlin.exclude("pre*Main/**", "post*Main/**")
            dependencies {
                implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:${libs.versions.serialization.get()}")
            }
        }
        commonTestFixtures {
            kotlin.setSrcDirs(listOf("test-fixtures"))
            dependencies {
                implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:${libs.versions.serialization.get()}")
            }
        }
        commonTest {
            kotlin.setSrcDirs(listOf("test"))
            resources.setSrcDirs(listOf("testData"))
        }
        generateTests {
            kotlin.setSrcDirs(listOf("generateTests"))
        }
    }
}

pluginDevKit {
    componentRegistrar = "io.ktor.compiler.KtorCompilerPluginRegistrar"
    commandLineProcessor = "io.ktor.compiler.KtorCommandLineProcessor"
    cliVersions(min = "2.2.0")
    useLatestBootstrap()
    versionHierarchy {
        split("2.2.20")
        split("2.4.0")
        split("2.5.0-Beta1")
        split("2.5.0-Beta2")
    }
    testAgainst("2.4.0")
    testAgainst.configureEach {
        test {
            dependencies {
                runtimeOnly("org.jetbrains.kotlin:kotlin-reflect:$version")
            }
        }
        testFixtures {
            dependencies {
                implementation("org.jetbrains.kotlin:kotlin-serialization-compiler-plugin-embeddable:$version")
                implementation("org.jetbrains.kotlin:kotlin-reflect:$version")
                implementation("com.android.tools:r8:9.5.33")
            }
        }
    }
    defaultTestVersion("2.4.0")

    testDataLibraries {
        register("ktor") {
            jvm("org.jetbrains.kotlin:kotlin-test:$version")
            jvm("io.ktor:ktor-server-core:${rootProject.version}")
            jvm("io.ktor:ktor-server-cio:${rootProject.version}")
            jvm("io.ktor:ktor-server-content-negotiation:${rootProject.version}")
            jvm("io.ktor:ktor-server-auth:${rootProject.version}")
            jvm("io.ktor:ktor-server-auth-jwt:${rootProject.version}")
            jvm("io.ktor:ktor-server-resources:${rootProject.version}")
            jvm("io.ktor:ktor-server-routing-openapi:${rootProject.version}")
            jvm("io.ktor:ktor-server-test-host:${rootProject.version}")
            jvm("io.ktor:ktor-client-core:${rootProject.version}")
            jvm("io.ktor:ktor-client-apache:${rootProject.version}")
            jvm("io.ktor:ktor-serialization-kotlinx-json:${rootProject.version}")
            jvm("io.ktor:ktor-openapi-schema:${rootProject.version}")
        }
    }
}

val testDataDirectory = layout.projectDirectory.dir("testData").asFile
val updateSnapshotsRequested =
    gradle.startParameter.taskNames.any { it == "updateSnapshots" || it.endsWith(":updateSnapshots") } ||
        providers.gradleProperty("updateTestData").isPresent

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    workingDir = rootDir
    maxHeapSize = "1g"
    systemProperty("testSamples.location", testDataDirectory.absolutePath)
    if (updateSnapshotsRequested) {
        systemProperty("testSamples.replaceSnapshots", "true")
    }
}

tasks.register("updateSnapshots") {
    group = "verification"
    dependsOn("defaultTest")
}
