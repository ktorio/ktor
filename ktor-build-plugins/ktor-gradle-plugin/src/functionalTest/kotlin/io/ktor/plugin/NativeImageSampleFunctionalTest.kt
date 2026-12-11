/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.plugin

import org.junit.jupiter.api.Disabled
import kotlin.test.Test

@Disabled("KTOR-4596: native-image functional tests remain disabled")
internal class NativeImageSampleFunctionalTest : AbstractKtorGradlePluginFunctionalTest() {
    @Test
    fun `native image sample builds`() {
        error("Native image functional test is disabled until KTOR-4596 is resolved")
    }
}
