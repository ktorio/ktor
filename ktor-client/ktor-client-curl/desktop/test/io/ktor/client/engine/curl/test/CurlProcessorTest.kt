/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.engine.curl.test

import io.ktor.client.engine.curl.*
import io.ktor.client.engine.curl.internal.*
import io.ktor.client.request.*
import io.ktor.client.test.base.*
import io.ktor.test.*
import kotlinx.coroutines.*
import kotlin.test.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class CurlProcessorTest {

    @Test
    fun `cancelling a request after the processor is closed does not throw`() = runTest(timeout = 5.seconds) {
        val processorJob = Job()
        val processor = CurlProcessor(processorJob)
        val callJob = Job()
        val request = HttpRequestBuilder().apply { url("$TEST_SERVER/content/stream/silent?id=0") }.build()
            .toCurlRequest(CurlClientEngineConfig(), callJob)
        // Undispatched to enqueue the request before the processor is closed.
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { processor.executeRequest(request) }

        processor.close()
        processorJob.complete()
        // Real time for the processor to close its dispatcher.
        withContext(Dispatchers.Default) { delay(100.milliseconds) }
        callJob.cancel()
    }
}
