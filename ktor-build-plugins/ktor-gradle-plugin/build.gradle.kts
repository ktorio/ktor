/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

import org.gradle.api.artifacts.Configuration
import org.gradle.api.attributes.Bundling
import org.gradle.api.attributes.Category
import org.gradle.api.attributes.LibraryElements
import org.gradle.api.attributes.Usage
import org.gradle.api.tasks.testing.logging.TestLogEvent
import org.gradle.language.jvm.tasks.ProcessResources
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.plugins.signing.SigningExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion
import org.jmailen.gradle.kotlinter.tasks.FormatTask
import org.jmailen.gradle.kotlinter.tasks.LintTask

plugins {
    id("ktorbuild.base")
    id("org.jetbrains.kotlin.jvm")
    id("com.gradle.plugin-publish")
    id("ktorbuild.codestyle")
    id("ktorbuild.compatibility")
    pluginDevKit("gradle-plugin")
    id("ktorbuild.publish")
}

group = "io.ktor"
description = "Ktor Gradle plugin"
val kotlinVersion = providers.gradleProperty("ktorbuild.kotlinVersion")
    .orElse(libs.versions.kotlin)
    .get()

tasks.withType<FormatTask>().configureEach {
    exclude("**/BuildConfig.kt")
    exclude("**/generated/**")
}
tasks.withType<LintTask>().configureEach {
    exclude("**/BuildConfig.kt")
    exclude("**/generated/**")
}

extensions.configure<SigningExtension> {
    isRequired = providers.environmentVariable("SIGN_KEY_ID").isPresent
}

// Resolves just the built jar of the `hotswap-agent-plugin` subproject (not its `compileOnly`
// hotswap-agent dependency, which never leaves that project) so it can be bundled as a resource
// below — the runtime jar merge in HotRun.kt then combines it with the consumer-resolved
// hotswap-agent dependency jar for `-javaagent:`.
val hotswapPluginArtifact: Configuration by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
    }
}

dependencies {
    implementation(gradleApi())

    compileOnly("org.jetbrains.kotlin:kotlin-gradle-plugin:$kotlinVersion")
    implementation("com.gradleup.shadow:shadow-gradle-plugin:9.1.0")
    implementation("com.google.cloud.tools:jib-gradle-plugin:3.5.4")
    implementation("org.graalvm.buildtools:native-gradle-plugin:0.10.6")

    hotswapPluginArtifact(project(":ktor-gradle-plugin-hotswap-agent"))

    testImplementation("org.jetbrains.kotlin:kotlin-gradle-plugin:$kotlinVersion")
    testImplementation("io.mockk:mockk:1.14.11")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit5:$kotlinVersion")
    testImplementation("org.junit.jupiter:junit-jupiter-params:5.14.4")

    constraints {
        // TODO: Check if this constraint is still needed after each JIB update
        implementation("org.apache.commons:commons-lang3:[3.18.0,)") {
            because("Versions 3.0..<3.18.0 are affected by CVE-2025-48924")
        }
    }
}

tasks.named<ProcessResources>("processResources") {
    from(hotswapPluginArtifact) {
        into("io/ktor/plugin/hotreload")
    }
}

kotlin {
    explicitApi()
    jvmToolchain(17)

    compilerOptions {
        // See https://docs.gradle.org/current/userguide/compatibility.html#kotlin
        languageVersion = KotlinVersion.KOTLIN_2_3
        apiVersion = KotlinVersion.KOTLIN_2_3
    }
}

// Include the project version for referencing the compiler plugin
buildConfig {
    packageName("io.ktor.plugin.generated")
    buildConfigField("String", "VERSION", "\"${project.version}\"")
    buildConfigField("String", "KTOR_VERSION", "\"${project.version}\"")
}

pluginDevKit {
    compilerPlugin(project(":ktor-compiler-plugin"))
    cliVersions(min = "2.2.0")
    useLatestBootstrap()
}

gradlePlugin {
    website = "https://ktor.io"
    vcsUrl = "https://github.com/ktorio/ktor"

    plugins {
        create("ktor").apply {
            id = "io.ktor.plugin"
            displayName = "Ktor Gradle Plugin"
            implementationClass = "io.ktor.plugin.KtorGradlePlugin"
            description = "Ktor Gradle Plugin configures deployment and version management for Ktor applications"
            tags = setOf("ktor", "kotlin", "web", "async", "asynchronous", "web-framework", "fatjar", "docker", "jib", "graalvm")
        }
    }
}

publishing.publications.withType<MavenPublication>().configureEach {
    if (!name.contains("PluginMarker")) {
        groupId = "io.ktor.plugin"
        artifactId = "plugin"
    }
}

val setupPluginUploadFromEnvironment = tasks.register("setupPluginUploadFromEnvironment") {
    doLast {
        val key = System.getenv("GRADLE_PUBLISH_KEY")
        val secret = System.getenv("GRADLE_PUBLISH_SECRET")

        if (key == null || secret == null) {
            throw GradleException("GRADLE_PUBLISH_KEY and/or GRADLE_PUBLISH_SECRET are not defined environment variables")
        }

        System.setProperty("gradle.publish.key", key)
        System.setProperty("gradle.publish.secret", secret)
    }
}

// This block is needed to show plugin tasks on --dry-run
//  and to not run task actions on ":plugin:task --dry-run".
//  The bug is known since June 2017 and still not fixed.
//  The workaround used below is described here: https://github.com/gradle/gradle/issues/2517#issuecomment-437490287
if (gradle.parent != null && gradle.parent!!.startParameter.isDryRun) {
    gradle.startParameter.isDryRun = true
}

tasks.named("publishPlugins") {
    dependsOn("test", setupPluginUploadFromEnvironment)
}

val publishToMavenLocal = tasks.named("publishToMavenLocal")
val publishCompilerPluginToMavenLocal = project(":ktor-compiler-plugin").tasks.named("publishToMavenLocal")
tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    testLogging.events(*TestLogEvent.values())
    systemProperty("ktor.version", project.version.toString())

    javaLauncher = javaToolchains.launcherFor {
        // Running Gradle 9.0+ requires at least Java 17
        languageVersion = JavaLanguageVersion.of(17)
    }

    // The plugin should be published to MavenLocal to be available in integration tests
    // We can't use GradleRunner.withPluginClasspath() because of https://github.com/gradle/gradle/issues/22466
    dependsOn(publishToMavenLocal)
    if (name.endsWith("FunctionalTest")) {
        dependsOn(publishCompilerPluginToMavenLocal)
    }
}
