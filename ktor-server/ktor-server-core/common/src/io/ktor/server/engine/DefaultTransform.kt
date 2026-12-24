/*
* Copyright 2014-2021 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
*/

package io.ktor.server.engine

import io.ktor.http.*
import io.ktor.http.cio.*
import io.ktor.http.cio.internals.*
import io.ktor.http.content.*
import io.ktor.server.application.*
import io.ktor.server.http.content.*
import io.ktor.server.plugins.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.util.logging.*
import io.ktor.util.pipeline.*
import io.ktor.utils.io.*
import io.ktor.utils.io.charsets.*
import io.ktor.utils.io.core.*
import kotlinx.coroutines.*
import kotlinx.io.*

internal val LOGGER = KtorSimpleLogger("io.ktor.server.engine.DefaultTransform")

/**
 * Default send transformation
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.engine.installDefaultTransformations)
 */
public fun ApplicationSendPipeline.installDefaultTransformations() {
    intercept(ApplicationSendPipeline.Render) { value ->
        val transformed = transformDefaultContent(call, value)
        if (transformed != null) proceedWith(transformed)
    }
}

/**
 * Default receive transformation
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.engine.installDefaultTransformations)
 */
@OptIn(ExperimentalKtorApi::class, InternalAPI::class)
public fun ApplicationReceivePipeline.installDefaultTransformations() {
    intercept(ApplicationReceivePipeline.Transform) { body ->
        val channel = body as? ByteReadChannel ?: return@intercept

        val transformed: Any? = when (call.receiveType.type) {
            ByteReadChannel::class -> null

            ByteArray::class -> readBufferedBody(channel) { it.readByteArray() }

            MultiPartData::class -> multiPartData(channel)

            Parameters::class -> {
                val contentType = withContentType(call) { call.request.contentType() }
                when {
                    contentType.match(ContentType.Application.FormUrlEncoded) -> {
                        val charset = call.request.contentCharset() ?: Charsets.UTF_8
                        readBufferedBody(channel) { parseQueryString(it.readText(charset)) }
                    }

                    contentType.match(ContentType.MultiPart.FormData) -> call.withBufferedReceivePermit {
                        Parameters.build {
                            multiPartData(
                                channel,
                                maxBufferedRequestBodySize = call.maxBufferedRequestBodySize
                            ).forEachPart { part ->
                                if (part is PartData.FormItem) {
                                    part.name?.let { partName ->
                                        append(partName, part.value)
                                    }
                                }

                                part.release()
                            }
                        }
                    }

                    else -> null // Respond UnsupportedMediaType? but what if someone else later would like to do it?
                }
            }

            else -> defaultPlatformTransformations(body)
        }
        if (transformed != null) {
            LOGGER.trace { "Transformed ${body::class} to ${transformed::class} for ${call.request.uri}" }
            proceedWith(transformed)
        } else {
            LOGGER.trace {
                "No Default Transformations found for ${body::class} and expected type ${call.receiveType} " +
                    "for call ${call.request.uri}"
            }
        }
    }
    val afterTransform = PipelinePhase("AfterTransform")
    insertPhaseAfter(ApplicationReceivePipeline.Transform, afterTransform)
    intercept(afterTransform) { body ->
        val channel = body as? ByteReadChannel ?: return@intercept
        if (call.receiveType.type != String::class) return@intercept
        val charset = withContentType(call) { call.request.contentCharset() } ?: Charsets.UTF_8
        val text = readBufferedBody(channel) { it.readText(charset) }
        proceedWith(text)
    }
}

internal expect suspend fun PipelineContext<Any, PipelineCall>.defaultPlatformTransformations(
    query: Any
): Any?

@OptIn(InternalAPI::class, ExperimentalKtorApi::class)
internal fun PipelineContext<*, PipelineCall>.multiPartData(
    rc: ByteReadChannel,
    maxBufferedRequestBodySize: Long = Long.MAX_VALUE
): MultiPartData {
    val contentType = call.request.header(HttpHeaders.ContentType)
        ?: throw UnsupportedMediaTypeException(null)

    val contentLength = call.request.header(HttpHeaders.ContentLength)?.toLong()

    try {
        return CIOMultipartDataBase(
            coroutineContext + Dispatchers.Unconfined,
            rc,
            contentType,
            contentLength,
            formFieldLimit = call.formFieldLimit,
            maxPartCount = call.maxPartCount,
            maxTotalSize = maxBufferedRequestBodySize
        )
    } catch (_: UnsupportedMediaTypeExceptionCIO) {
        throw UnsupportedMediaTypeException(ContentType.parse(contentType))
    }
}

@OptIn(ExperimentalKtorApi::class, InternalAPI::class)
private suspend fun <T> PipelineContext<*, PipelineCall>.readBufferedBody(
    channel: ByteReadChannel,
    convert: (kotlinx.io.Buffer) -> T
): T {
    val sizeLimit = call.maxBufferedRequestBodySize
    val isLimited = isEnabledBufferedBodyLimit(sizeLimit)
    val declaredLength = call.request.contentLength()
    if (isLimited && declaredLength != null && declaredLength > sizeLimit) throw PayloadTooLargeException(sizeLimit)

    return call.withBufferedReceivePermit {
        val buffer = when {
            isLimited -> channel.readBuffer(sizeLimit + 1)
            else -> channel.readBuffer()
        }
        if (isLimited && buffer.size > sizeLimit) {
            buffer.clear()
            throw PayloadTooLargeException(sizeLimit)
        }
        if (channel.isClosedForRead) {
            channel.closedCause?.let { throw it }
        }
        convert(buffer)
    }
}

private fun isEnabledBufferedBodyLimit(sizeLimit: Long): Boolean =
    sizeLimit > 0 && sizeLimit != Int.MAX_VALUE.toLong() && sizeLimit < Long.MAX_VALUE

internal inline fun <R> withContentType(call: PipelineCall, block: () -> R): R = try {
    block()
} catch (parseFailure: BadContentTypeFormatException) {
    throw BadRequestException(
        "Illegal Content-Type header format: ${call.request.headers[HttpHeaders.ContentType]}",
        parseFailure
    )
}

internal suspend fun ByteReadChannel.readText(charset: Charset): String =
    readBuffer().readText(charset)
