/*
 * Copyright 2014-2025 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

description = ""

plugins {
    id("ktorbuild.project.internal")
    id("ktorbuild.project.flaky-tests")
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation(projects.ktorServerForwardedHeader)
            implementation(projects.ktorServerAutoHeadResponse)
            implementation(projects.ktorServerStatusPages)
            implementation(projects.ktorServerHsts)
            implementation(projects.ktorServerWebsockets)
            implementation(projects.ktorServerSse)
            implementation(projects.ktorNetwork)
            api(projects.ktorServerTestBase)
        }

        jvmMain.dependencies {
            implementation(projects.ktorServerCompression)
            implementation(projects.ktorServerPartialContent)
            implementation(projects.ktorServerConditionalHeaders)
            implementation(projects.ktorServerDefaultHeaders)
            implementation(projects.ktorServerRequestValidation)
        }
    }
}
