/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.plugins

import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.http.cio.*
import io.ktor.http.content.*
import io.ktor.util.logging.*
import io.ktor.utils.io.*
import io.ktor.utils.io.core.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.io.RawSource
import kotlinx.io.Source

private val LOGGER = KtorSimpleLogger("io.ktor.client.plugins.defaultTransformers")

/**
 * Install default transformers.
 * Usually installed by default so there is no need to use it
 * unless you have disabled it via [HttpClientConfig.useDefaultTransformers].
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.defaultTransformers)
 */
@OptIn(InternalAPI::class)
public fun HttpClient.defaultTransformers() {
    requestPipeline.intercept(HttpRequestPipeline.Render) { body ->
        if (context.headers[HttpHeaders.Accept] == null) {
            context.headers.append(HttpHeaders.Accept, "*/*")
        }

        val contentType = context.contentType()
        val content = when (body) {
            is String -> {
                TextContent(body, contentType ?: ContentType.Text.Plain)
            }

            is ByteArray -> object : OutgoingContent.ByteArrayContent() {
                override val contentType: ContentType = contentType ?: ContentType.Application.OctetStream
                override val contentLength: Long = body.size.toLong()
                override fun bytes(): ByteArray = body
            }

            is ByteReadChannel -> object : OutgoingContent.ReadChannelContent() {
                override val contentLength = context.headers[HttpHeaders.ContentLength]?.toLong()
                override val contentType: ContentType = contentType ?: ContentType.Application.OctetStream
                override fun readFrom(): ByteReadChannel = body
            }

            is RawSource -> object : OutgoingContent.ReadChannelContent() {
                override val contentLength = context.headers[HttpHeaders.ContentLength]?.toLong()
                override val contentType: ContentType = contentType ?: ContentType.Application.OctetStream
                override fun readFrom(): ByteReadChannel = ByteReadChannel(body)
            }

            is OutgoingContent -> body

            else -> platformRequestDefaultTransform(contentType, context, body)
        }
        if (content?.contentType != null) {
            context.headers.remove(HttpHeaders.ContentType)
            LOGGER.trace { "Transformed with default transformers request body for ${context.url} from ${body::class}" }
            proceedWith(content)
        }
    }

    val clientScope = this
    responsePipeline.intercept(HttpResponsePipeline.Parse) { (info, body) ->
        if (body !is ByteReadChannel) return@intercept
        val response = context.response

        val result = when (info.type) {
            Unit::class -> {
                body.cancel()
                proceedWith(HttpResponseContainer(info, Unit))
            }

            Int::class -> {
                proceedWith(HttpResponseContainer(info, body.readBuffer().readText().toInt()))
            }

            Source::class,
            Input::class -> {
                proceedWith(HttpResponseContainer(info, body.readBuffer()))
            }

            ByteArray::class -> {
                val bytes = body.toByteArray()
                checkContentLength(
                    status = context.response.status,
                    contentLength = context.response.contentLength(),
                    bodySize = bytes.size.toLong(),
                    method = context.request.method
                )

                proceedWith(HttpResponseContainer(info, bytes))
            }

            // The body is in memory. There are no resources to track, so return the body as is
            ByteReadChannel::class if response is SavedHttpResponse -> {
                proceedWith(HttpResponseContainer(info, body))
            }

            // The body is a live engine stream. Copy it through a coroutine to tie the stream to the call:
            // - the call job doesn't complete until the body is fully copied (responseJobHolder)
            // - a read failure cancels the response
            // - cancellation propagates both ways between the returned channel and the engine stream
            // The copy runs in the client scope, so it starts even if the call job has already completed
            ByteReadChannel::class -> {
                val responseJobHolder = Job(response.coroutineContext.job)
                val byteChannel = ByteChannel()
                val channel: ByteReadChannel = clientScope.writer(channel = byteChannel) {
                    try {
                        body.copyTo(channel, limit = Long.MAX_VALUE)
                        body.rethrowCloseCauseIfNeeded()
                    } catch (cause: CancellationException) {
                        response.cancel(cause)
                        throw cause
                    } catch (cause: Throwable) {
                        response.cancel("Receive failed", cause)
                        throw cause
                    }
                }.also { writerJob ->
                    // writer finishes → complete responseJobHolder
                    writerJob.invokeOnCompletion {
                        responseJobHolder.complete()
                    }
                    // response job cancels → cancel output
                    byteChannel.attachJob(response.coroutineContext.job)
                    // output cancels → cancel source
                    body.attachWriterJob(writerJob)
                }.channel

                proceedWith(HttpResponseContainer(info, channel))
            }

            HttpStatusCode::class -> {
                body.cancel()
                proceedWith(HttpResponseContainer(info, response.status))
            }

            MultiPartData::class -> {
                val rawContentType = checkNotNull(context.response.headers[HttpHeaders.ContentType]) {
                    "No content type provided for multipart"
                }
                val contentType = ContentType.parse(rawContentType)
                check(contentType.match(ContentType.MultiPart.FormData)) {
                    "Expected multipart/form-data, got $contentType"
                }

                val contentLength = context.response.headers[HttpHeaders.ContentLength]?.toLong()
                val body = CIOMultipartDataBase(coroutineContext, body, rawContentType, contentLength)
                val parsedResponse = HttpResponseContainer(info, body)

                proceedWith(parsedResponse)
            }

            else -> null
        }
        if (result != null) {
            LOGGER.trace {
                "Transformed with default transformers response body for ${context.request.url} to ${info.type}"
            }
        }
    }

    platformResponseDefaultTransformers()
}

internal expect fun platformRequestDefaultTransform(
    contentType: ContentType?,
    context: HttpRequestBuilder,
    body: Any
): OutgoingContent?

internal expect fun HttpClient.platformResponseDefaultTransformers()
