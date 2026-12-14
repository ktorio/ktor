/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

@file:Suppress("UnstableApiUsage")

pluginManagement {
    repositories {
        configureRepositories {
            gradlePluginPortal()
        }
    }
}

dependencyResolutionManagement {
    repositories {
        configureRepositories()
    }

    versionCatalogs {
        create("libs") {
            if (!file("gradle/libs.versions.toml").exists() && file("../gradle/libs.versions.toml").exists()) {
                from(files("../gradle/libs.versions.toml"))
            }

            downgradeTestDependencies()
        }

        create("kotlinWrappers") {
            from("org.jetbrains.kotlin-wrappers:kotlin-wrappers-catalog:2026.1.9")
        }
    }
}

private fun RepositoryHandler.configureRepositories(configure: RepositoryHandler.() -> Unit = {}) {
    // Google repository should go first as it has a content filter that handles all Android dependencies
    // before trying to resolve them via other repositories
    google {
        content {
            includeGroupAndSubgroups("androidx")
            includeGroupAndSubgroups("com.google")
            includeGroupAndSubgroups("com.android")
            excludeGroup("com.google.code.gson")
        }
    }
    configure()
    val privateRepositoryUrl = providers.environmentVariable("KTOR_PRIVATE_REPOSITORY_URL").orNull
    if (privateRepositoryUrl != null) {
        maven(privateRepositoryUrl) {
            name = "KtorPrivate"
            credentials {
                username = providers.environmentVariable("KTOR_PRIVATE_REPOSITORY_USER").orNull
                password = providers.environmentVariable("KTOR_PRIVATE_REPOSITORY_PASSWORD").orNull
            }
        }
    }
    mavenCentral()
    mavenLocal()

    exclusiveContent {
        forRepository {
            maven("https://redirector.kotlinlang.org/maven/ktor-eap") { name = "KtorEAP" }
        }
        filter { includeVersionByRegex("io.ktor", ".+", ".+-eap-\\d+") }
    }

    exclusiveContent {
        forRepository {
            maven("https://packages.jetbrains.team/maven/p/ktor/test-metadata") {
                name = "KtorTestMetadata"
                credentials {
                    username = providers.gradleProperty("spaceUsername").orNull
                    password = providers.gradleProperty("spaceToken").orNull
                }
            }
        }
        filter { includeGroup("io.ktor.test.metadata") }
    }
}

private fun VersionCatalogBuilder.downgradeTestDependencies() {
    val testJdk = providers.gradleProperty("test.jdk").orNull?.toInt() ?: return

    if (testJdk < 11) version("logback", "1.3.14") // Java 8 support has been dropped in Logback 1.4.x
}
