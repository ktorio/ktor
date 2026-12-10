/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

plugins {
    id("org.jetbrains.kotlinx.artifacts-validator-plugin")
}

gradle.lifecycle.beforeProject {
    val hasPublications = provider { pluginManager.hasPlugin("maven-publish") }

    // The plugin registers tasks in all projects and writes empty dumps for projects without publications
    tasks.named { it == "dumpArtifacts" }.configureEach {
        onlyIf("Project has Maven publications") { hasPublications.get() }
    }
}
