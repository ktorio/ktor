/*
 * Copyright 2014-2019 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.servlet.jakarta

import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.response.*
import io.ktor.util.cio.*
import io.ktor.utils.io.*
import jakarta.servlet.http.HttpServletResponse
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

public abstract class ServletApplicationResponse(
    call: PipelineCall,
    protected val servletResponse: HttpServletResponse,
    private val managedByEngineHeaders: Set<String>
) : BaseApplicationResponse(call) {
    private val headersBuilder = HeadersBuilder()

    override fun setStatus(statusCode: HttpStatusCode) {
        servletResponse.status = statusCode.value
    }

    override val headers: ResponseHeaders = object : ResponseHeaders() {
        override val managedByEngineHeaders = this@ServletApplicationResponse.managedByEngineHeaders

        override fun engineAppendHeader(name: String, value: String) {
            servletResponse.addHeader(name, value)
            headersBuilder.append(name, value)
        }

        override fun getEngineHeaderNames(): List<String> = headersBuilder.names().toList()
        override fun getEngineHeaderValues(name: String): List<String> = headersBuilder.getAll(name).orEmpty()
    }

    protected abstract fun createResponseJob(): ReaderJob

    @Volatile
    protected var completed: Boolean = false

    private val responseJob = lazy {
        createResponseJob()
    }

    private val responseChannel = lazy {
        responseJob.value.channel
    }

    internal suspend fun awaitResponseWriter() {
        if (!responseJob.isInitialized()) return

        responseJob.value.apply {
            runCatching {
                channel.flushAndClose()
            }.onFailure {
                currentCoroutineContext().ensureActive()
            }
            join()
        }
    }

    override suspend fun respondOutgoingContent(content: OutgoingContent) {
        try {
            super.respondOutgoingContent(content)
        } finally {
            withContext(NonCancellable) {
                awaitResponseWriter()
            }
        }
    }

    @OptIn(InternalAPI::class)
    override suspend fun respondWriteChannelContent(content: OutgoingContent.WriteChannelContent) {
        if (content is OutputStreamContent) {
            content.writeTo(servletResponse.outputStream)
            return
        }
        super.respondWriteChannelContent(content)
    }

    public final override suspend fun responseChannel(): ByteWriteChannel = responseChannel.value

    init {
        pipeline.intercept(ApplicationSendPipeline.Engine) {
            if (completed) return@intercept
            completed = true

            if (responseJob.isInitialized()) {
                awaitResponseWriter()
                return@intercept
            }

            try {
                @Suppress("BlockingMethodInNonBlockingContext")
                servletResponse.flushBuffer()
            } catch (cause: Throwable) {
                throw ChannelWriteException(exception = cause)
            }
        }
    }
}
