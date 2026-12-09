/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

description = "Validation support for Ktor Server"

plugins {
    id("ktorbuild.project.server-plugin")
}

kotlin {
    compilerOptions {
        optIn.add("io.ktor.utils.io.ExperimentalKtorApi")
    }
}
