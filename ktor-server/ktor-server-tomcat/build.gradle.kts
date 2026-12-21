/*
 * Copyright 2014-2025 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

description = ""

plugins {
    id("ktorbuild.project.library")
    id("ktorbuild.project.flaky-tests")
}

kotlin {
    sourceSets {
        jvmMain.dependencies {
            api(projects.ktorServerCore)
            api(projects.ktorServerServlet)
            api(libs.tomcat.catalina)
            api(libs.tomcat.embed.core)
        }
        jvmTest.dependencies {
            implementation(projects.ktorServerTestBase)
            implementation(projects.ktorServerTestSuites)
            implementation(projects.ktorServerCore)
        }
    }
}
