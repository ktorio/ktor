/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("ktorbuild.base")
    id("ktorbuild.codestyle")
}

description = "HotSwapAgent plugin that reloads a Ktor application's modules after a class redefinition"

kotlin {
    jvmToolchain(17)
}

dependencies {
    // SPI annotations/classes only — never bundled. hotswap-agent is GPLv2 and is resolved as an
    // ordinary Maven dependency in the *consumer's* build (see HotRun.kt); this module only compiles
    // against its API to produce our own small, separately-licensed plugin class.
    compileOnly("org.hotswapagent:hotswap-agent:2.0.3")
}

tasks.jar {
    // Fixed name, independent of project version, so `plugin/build.gradle.kts` and `HotRun.kt` can
    // agree on the bundled resource path without depending on a resolved version string.
    archiveBaseName.set("hotswap-agent-plugin")
    archiveVersion.set("")
}
