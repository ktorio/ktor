/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

plugins {
    id("ktorbuild.project.server-plugin")
    id("kotlinx-serialization")
}

kotlin {
    jvmToolchain(21)

    compilerOptions {
        freeCompilerArgs.add("-Xcontext-parameters")
        optIn.add("io.ktor.utils.io.ExperimentalKtorApi")
        optIn.add("io.ktor.utils.io.InternalAPI")
        optIn.add("kotlin.time.ExperimentalTime")
    }

    sourceSets {
        jvmMain.dependencies {
            api(projects.ktorHttp)
            api(projects.ktorServerAuth)
            api(projects.ktorClientCore)
            implementation(projects.ktorClientCio)
            api(libs.kotlinx.serialization.core)

            implementation(libs.opensaml.core.api)
            implementation(libs.opensaml.saml.api)
            implementation(libs.opensaml.security.api)
            implementation(libs.opensaml.xmlsec.api)
            implementation(libs.opensaml.messaging.api)

            implementation(libs.opensaml.saml.impl)
            implementation(libs.opensaml.xmlsec.impl)

            runtimeOnly(libs.opensaml.core.impl)
            runtimeOnly(libs.opensaml.security.impl)
            runtimeOnly(libs.opensaml.messaging.impl)
        }

        jvmTest.dependencies {
            implementation(projects.ktorNetworkTlsCertificates)
            implementation(projects.ktorClientMock)
        }
    }
}
