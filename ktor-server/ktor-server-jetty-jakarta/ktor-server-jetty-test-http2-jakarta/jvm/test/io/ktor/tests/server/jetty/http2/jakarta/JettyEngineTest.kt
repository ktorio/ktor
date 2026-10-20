/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.tests.server.jetty.http2.jakarta

import io.ktor.server.jetty.jakarta.*
import io.ktor.server.testing.suites.*
import kotlin.test.Ignore
import kotlin.test.Test

class JettyEngineHttp2CompressionTest :
    CompressionTestSuite<JettyApplicationEngine, JettyApplicationEngineBase.Configuration>(Jetty)

class JettyEngineHttp2ContentTest :
    ContentTestSuite<JettyApplicationEngine, JettyApplicationEngineBase.Configuration>(Jetty) {
    @Ignore // KTOR-9263
    override fun funkyChunked() {
        super.funkyChunked()
    }
}

class JettyEngineHttp2HttpServerCommonTest :
    HttpServerCommonTestSuite<JettyApplicationEngine, JettyApplicationEngineBase.Configuration>(Jetty) {
    override fun testFlushingHeaders() {
        // no op
    }
}

class JettyEngineHttp2HttpServerJvmTest :
    HttpServerJvmTestSuite<JettyApplicationEngine, JettyApplicationEngineBase.Configuration>(Jetty) {
    @Ignore
    override fun testPipelining() {
    }

    @Ignore
    override fun testPipeliningWithFlushingHeaders() {
    }
}

class JettyEngineHttp2SustainabilityTest :
    SustainabilityTestSuite<JettyApplicationEngine, JettyApplicationEngineBase.Configuration>(Jetty) {
    @Ignore
    override fun validateCallCoroutineContext() {
    }
}

class JettyEngineServerPluginsTest :
    ServerPluginsTestSuite<JettyApplicationEngine, JettyApplicationEngineBase.Configuration>(Jetty) {
    init {
        enableHttp2 = false
        enableSsl = false
    }
}

class JettyEngineHooksTest :
    HooksTestSuite<JettyApplicationEngine, JettyApplicationEngineBase.Configuration>(Jetty)

class JettyEngineHttp2HttpRequestLifecycleTest :
    HttpRequestLifecycleTest<JettyApplicationEngine, JettyApplicationEngineBase.Configuration>(Jetty) {
    @Ignore // Jetty handles pipelined requests one at a time, so only the first one starts
    override fun testPipelinedRequestsCancelledOnDisconnect() {
    }
}
