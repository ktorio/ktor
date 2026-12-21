/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

@file:Suppress("UnstableApiUsage")

// Snapshot of ktorio/ktor-build-plugins at 6ce7c347c5175765c2eba3ac302f40129976d803.
enableFeaturePreview("STABLE_CONFIGURATION_CACHE")
enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

pluginManagement {
    val kotlinVersion = providers.gradleProperty("ktorbuild.kotlinVersion").orElse("2.3.21").get()

    repositories {
        gradlePluginPortal()

        val kotlinRepoUrl = providers.gradleProperty("kotlin_repo_url").orNull
        if (kotlinRepoUrl != null) maven(kotlinRepoUrl) { name = "KotlinDev" }
    }

    plugins {
        id("org.jetbrains.kotlin.jvm") version kotlinVersion
        id("org.jetbrains.kotlin.multiplatform") version kotlinVersion
        id("org.jetbrains.kotlin.plugin.serialization") version kotlinVersion
        id("com.github.gmazzo.buildconfig") version "6.0.7"
        id("com.gradle.plugin-publish") version "1.3.1"
    }

    includeBuild("../build-settings-logic")
    includeBuild("../build-logic")
}

plugins {
    id("ktorsettings")
    id("ktorsettings.artifacts-validation")
    kotlin("compiler.plugin.devkit") version "0.2.0"
}

dependencyResolutionManagement {
    repositories {
        mavenLocal()
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

rootProject.name = "ktor-build-plugins"

include("ktor-compiler-plugin", "ktor-gradle-plugin", "ktor-gradle-plugin-hotswap-agent")