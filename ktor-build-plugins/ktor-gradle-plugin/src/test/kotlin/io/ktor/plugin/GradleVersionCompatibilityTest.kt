/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.plugin

import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class GradleVersionCompatibilityTest : IntegrationTest() {
    @ParameterizedTest
    @ValueSource(strings = ["8.11", "8.14", "9.0.0"])
    fun testProjectBuild(gradleVersion: String) {
        runBuild { withGradleVersion(gradleVersion) }
    }
}
