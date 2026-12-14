/*
 * Copyright 2014-2025 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

description = ""

plugins {
    id("ktorbuild.project.library")
    id("ktorbuild.project.flaky-tests")
}

kotlin {
    // The minimal JVM version required for Tomcat 10
    jvmToolchain(11)

    sourceSets {
        jvmMain.dependencies {
            api(projects.ktorServerCore)
            api(projects.ktorServerServletJakarta)
            api(libs.tomcat.catalina.jakarta)
            api(libs.tomcat.embed.core.jakarta)
        }
        jvmTest.dependencies {
            implementation(projects.ktorServerTestBase)
            implementation(projects.ktorServerTestSuites)
            implementation(projects.ktorServerCore)
            implementation(projects.ktorServerContentNegotiation)
            implementation(projects.ktorSerializationJackson)
            implementation(projects.ktorClientContentNegotiation)
            implementation(libs.jackson.databind)
            implementation(libs.jackson.module.kotlin)
        }
    }
}
