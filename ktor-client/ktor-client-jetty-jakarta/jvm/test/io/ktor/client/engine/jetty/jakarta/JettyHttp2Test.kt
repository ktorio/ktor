/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.engine.jetty.jakarta

import io.ktor.client.tests.*
import kotlin.test.Ignore
import kotlin.test.Test

class JettyHttp2Test : Http2Test<JettyEngineConfig>(Jetty) {

    // Socket timeout is applied as the HTTP/2 session idle timeout, which doesn't cover active streams
    @Ignore
    @Test
    override fun `socket timeout is enforced`() {}

    @Ignore
    @Test
    override fun `per-request socket timeout overrides client socket timeout`() {}

    @Ignore
    @Test
    override fun `socket timeout does not fail other streams`() {}
}
