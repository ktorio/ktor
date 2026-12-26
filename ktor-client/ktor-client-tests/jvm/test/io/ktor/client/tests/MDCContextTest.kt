/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.tests

import io.ktor.client.engine.mock.*
import io.ktor.client.request.*
import io.ktor.client.test.base.*
import kotlinx.coroutines.slf4j.MDCContext
import kotlinx.coroutines.withContext
import org.slf4j.MDC
import kotlin.test.Test
import kotlin.test.assertEquals

class MDCContextTest {

    @Test
    fun `MDC context is preserved in engine`() = testWithEngine(MockEngine) {
        val mdcValues = mutableListOf<String?>()

        config {
            engine {
                addHandler {
                    mdcValues += MDC.get("requestId")
                    respondOk()
                }
            }
        }

        test { client ->
            withContext(MDCContext(mapOf("requestId" to "1"))) { client.get("/") }
            withContext(MDCContext(mapOf("requestId" to "2"))) { client.get("/") }
            client.get("/")

            assertEquals(listOf("1", "2", null), mdcValues)
        }
    }
}
