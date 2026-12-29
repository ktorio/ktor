/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.engine.java

import io.ktor.client.tests.*
import java.net.http.HttpClient
import kotlin.test.Ignore
import kotlin.test.Test

class JavaHttp2Test : Http2Test<JavaHttpConfig>(Java) {
    override fun JavaHttpConfig.enableHttp2() {
        protocolVersion = HttpClient.Version.HTTP_2
    }

    @Ignore // Engine doesn't support socket timeout
    @Test
    override fun `socket timeout is enforced`() {}

    @Ignore // Engine doesn't support socket timeout
    @Test
    override fun `per-request socket timeout overrides client socket timeout`() {}

    @Ignore // Engine doesn't support socket timeout
    @Test
    override fun `socket timeout does not fail other streams`() {}
}
