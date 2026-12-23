/*
 * Copyright 2014-2025 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.utils

import io.ktor.http.*
import io.ktor.util.*
import io.ktor.utils.io.*

private val DecompressionListAttribute: AttributeKey<MutableList<String>> = AttributeKey("DecompressionListAttribute")

/**
 * This function should be used for engines which apply decompression but don't drop compression headers
 * (like js and Curl) to make sure all the plugins and checks work with the correct content length and encoding.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.utils.dropCompressionHeaders)
 */
@InternalAPI
public fun HeadersBuilder.dropCompressionHeaders(
    method: HttpMethod,
    attributes: Attributes,
    alwaysRemove: Boolean = false,
) {
    if (method == HttpMethod.Head || method == HttpMethod.Options) return
    when (val header = get(HttpHeaders.ContentEncoding)) {
        null -> if (!alwaysRemove) return
        else -> attributes.computeIfAbsent(DecompressionListAttribute) { mutableListOf<String>() }.add(header)
    }
    remove(HttpHeaders.ContentEncoding)
    remove(HttpHeaders.ContentLength)
}

/**
 * This function should be used for engines which apply decompression but don't drop compression headers
 * (like js and Curl) to make sure all the plugins and checks work with the correct content length and encoding.
 *
 * Headers of a response that can't have a body because of its [status] (1xx, 204 or 304) are kept: there is nothing
 * to decompress, and they describe the selected representation.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.utils.dropCompressionHeaders)
 */
@InternalAPI
public fun HeadersBuilder.dropCompressionHeaders(
    method: HttpMethod,
    status: HttpStatusCode,
    attributes: Attributes,
    alwaysRemove: Boolean = false,
) {
    if (status.isBodiless()) return
    dropCompressionHeaders(method, attributes, alwaysRemove)
}

/**
 * Responses with these statuses always end at the header section (RFC 9112, section 6.3).
 */
internal fun HttpStatusCode.isBodiless(): Boolean =
    value in 100..199 || value == HttpStatusCode.NoContent.value || value == HttpStatusCode.NotModified.value
