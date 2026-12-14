/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.websockets

import io.ktor.util.*
import io.ktor.websocket.*
import kotlin.test.*

class WebSocketExtensionsConfigTest {

    @Test
    fun `extension using rsv3 can be installed`() {
        val config = WebSocketExtensionsConfig()
        config.install(TestExtensionFactory("a", rsv3 = true))
        assertEquals(1, config.build().size)
    }

    @Test
    fun `extensions using different rsv bits can be installed together`() {
        val config = WebSocketExtensionsConfig()
        config.install(TestExtensionFactory("a", rsv1 = true))
        config.install(TestExtensionFactory("b", rsv2 = true))
        config.install(TestExtensionFactory("c", rsv3 = true))
        config.install(TestExtensionFactory("d"))
        assertEquals(4, config.build().size)
    }

    @Test
    fun `extensions using the same rsv bit conflict`() {
        for (bit in 1..3) {
            val config = WebSocketExtensionsConfig()
            config.install(TestExtensionFactory("a", rsv1 = bit == 1, rsv2 = bit == 2, rsv3 = bit == 3))
            val error = assertFailsWith<IllegalStateException> {
                config.install(TestExtensionFactory("b", rsv1 = bit == 1, rsv2 = bit == 2, rsv3 = bit == 3))
            }
            assertContains(error.message.orEmpty(), "RSV$bit")
        }
    }

    @Test
    fun `failed install does not reserve rsv bits`() {
        val config = WebSocketExtensionsConfig()
        config.install(TestExtensionFactory("a", rsv1 = true))
        assertFailsWith<IllegalStateException> {
            config.install(TestExtensionFactory("b", rsv1 = true, rsv2 = true))
        }
        config.install(TestExtensionFactory("c", rsv2 = true))
        assertEquals(2, config.build().size)
    }

    private class TestExtensionFactory(
        name: String,
        override val rsv1: Boolean = false,
        override val rsv2: Boolean = false,
        override val rsv3: Boolean = false,
    ) : WebSocketExtensionFactory<Unit, TestExtension> {
        override val key: AttributeKey<TestExtension> = AttributeKey(name)

        override fun install(config: Unit.() -> Unit): TestExtension = TestExtension(this)
    }

    private class TestExtension(
        override val factory: WebSocketExtensionFactory<Unit, out WebSocketExtension<Unit>>
    ) : WebSocketExtension<Unit> {
        override val protocols: List<WebSocketExtensionHeader> = emptyList()
        override fun clientNegotiation(negotiatedProtocols: List<WebSocketExtensionHeader>): Boolean = true
        override fun serverNegotiation(
            requestedProtocols: List<WebSocketExtensionHeader>
        ): List<WebSocketExtensionHeader> = emptyList()
        override fun processOutgoingFrame(frame: Frame): Frame = frame
        override fun processIncomingFrame(frame: Frame): Frame = frame
    }
}
