/*
 * Copyright 2014-2025 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

description = "Rate Limit plugin for Ktor Server"

plugins {
    id("ktorbuild.project.server-plugin")
}

kotlin {
    compilerOptions {
        freeCompilerArgs.add("-Xcontext-parameters")
    }
    sourceSets {
        commonMain.dependencies {
            api(projects.ktorRateLimit)
        }
        commonTest.dependencies {
            implementation(projects.ktorServerAuth)
        }
    }
}
