/*
 * Copyright 2014-2022 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.plugins.contentnegotiation

import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.server.application.*
import io.ktor.server.plugins.*
import io.ktor.server.request.*
import io.ktor.util.logging.*
import io.ktor.util.reflect.*
import io.ktor.utils.io.*
import io.ktor.utils.io.charsets.*
import kotlinx.io.readByteArray

@OptIn(ExperimentalKtorApi::class, InternalAPI::class)
internal fun PluginBuilder<ContentNegotiationConfig>.convertRequestBody() {
    onCallReceive { call ->
        val registrations = pluginConfig.registrations
        val requestedType = call.receiveType

        if (requestedType.type == ByteReadChannel::class) return@onCallReceive
        if (requestedType.type in pluginConfig.ignoredTypes) {
            LOGGER.trace {
                "Skipping for request type ${requestedType.type} because the type is ignored."
            }
            return@onCallReceive
        }

        transformBody { body: ByteReadChannel ->
            val requestContentType = try {
                call.request.contentType().withoutParameters()
            } catch (parseFailure: BadContentTypeFormatException) {
                throw BadRequestException(
                    "Illegal Content-Type header format: ${call.request.headers[HttpHeaders.ContentType]}",
                    parseFailure
                )
            }

            val charset = call.request.contentCharset() ?: Charsets.UTF_8
            val maxBufferedRequestBodySize = call.maxBufferedRequestBodySize
            val matchingRegistrations = registrations.filter {
                requestContentType.match(it.contentType.withoutParameters())
            }
            if (matchingRegistrations.isEmpty()) return@transformBody body
            if (!isEnabledBufferedRequestBodyLimit(maxBufferedRequestBodySize)) {
                return@transformBody call.withBufferedReceivePermit {
                    matchingRegistrations.firstNotNullOfOrNull { registration ->
                        convertBody(body, charset, registration, requestedType, requestContentType)
                    } ?: body
                }
            }

            val declaredLength = call.request.contentLength()
            if (declaredLength != null && declaredLength > maxBufferedRequestBodySize) {
                throw PayloadTooLargeException(maxBufferedRequestBodySize)
            }

            call.withBufferedReceivePermit {
                val bufferedBody = body.readLimited(maxBufferedRequestBodySize)
                val convertedBody = matchingRegistrations.firstNotNullOfOrNull { registration ->
                    convertBody(
                        ByteReadChannel(bufferedBody),
                        charset,
                        registration,
                        requestedType,
                        requestContentType
                    )
                }
                if (convertedBody == null) {
                    LOGGER.trace { "No suitable content converter found for request type ${requestedType.type}" }
                }
                convertedBody ?: ByteReadChannel(bufferedBody)
            }
        }
    }
}

private suspend fun convertBody(
    body: ByteReadChannel,
    charsets: Charset,
    registration: ConverterRegistration,
    receiveType: TypeInfo,
    requestContentType: ContentType
): Any? {
    if (!requestContentType.match(registration.contentType.withoutParameters())) {
        LOGGER.trace {
            "Skipping content converter for request type ${receiveType.type} because " +
                "content type $requestContentType does not match ${registration.contentType}"
        }
        return null
    }

    val isEmpty = body.isClosedForRead || !body.awaitContent()
    val isNullable = receiveType.isNullable
    if (isEmpty && isNullable) {
        return NullBody
    }

    val convertedBody = try {
        registration.converter.deserialize(charsets, receiveType, body)
    } catch (cause: PayloadTooLargeException) {
        throw cause
    } catch (cause: Throwable) {
        throw BadRequestException("Failed to convert request body to ${receiveType.type}", cause)
    }
    return convertedBody ?: if (isNullable) NullBody else null
}

private suspend fun ByteReadChannel.readLimited(maxBufferedRequestBodySize: Long): ByteArray {
    val buffer = readBuffer(maxBufferedRequestBodySize + 1)
    if (buffer.size > maxBufferedRequestBodySize) {
        buffer.clear()
        throw PayloadTooLargeException(maxBufferedRequestBodySize)
    }
    return buffer.readByteArray()
}

private fun isEnabledBufferedRequestBodyLimit(maxBufferedRequestBodySize: Long): Boolean =
    maxBufferedRequestBodySize > 0 && maxBufferedRequestBodySize != Int.MAX_VALUE.toLong() &&
        maxBufferedRequestBodySize < Long.MAX_VALUE
