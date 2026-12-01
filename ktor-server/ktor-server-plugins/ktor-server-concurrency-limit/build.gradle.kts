/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

description = "Concurrency Limit plugin for Ktor Server"

plugins {
    id("ktorbuild.project.server-plugin")
}

kotlin {
    sourceSets {
        jvmTest.dependencies {
            implementation(projects.ktorServerNetty)
            implementation(projects.ktorClientCio)
            implementation(projects.ktorServerAuth)
        }
    }
}
