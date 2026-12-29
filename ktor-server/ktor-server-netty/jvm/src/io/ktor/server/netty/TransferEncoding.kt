/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.netty

private const val CHUNKED_VALUE = "chunked"

/**
 * Name of the system property that overrides the set of transfer codings accepted in a request's
 * `Transfer-Encoding` header. The value is a comma-separated list, for example `chunked,gzip,zstd`.
 * `chunked` is always accepted, whether or not it is listed.
 */
internal const val TRANSFER_ENCODINGS_PROPERTY: String = "io.ktor.http.transferEncodings"

/**
 * Transfer codings that are accepted by default (lowercase): `chunked` plus the content codings that Ktor supports.
 * The obsolete `identity` is deliberately not part of the list (RFC 9112 §6.1).
 */
internal val DefaultKnownTransferEncodings: Array<String> =
    arrayOf(CHUNKED_VALUE, "gzip", "x-gzip", "deflate", "compress", "x-compress", "br", "zstd")

/**
 * Transfer codings accepted by the server, taken from the [TRANSFER_ENCODINGS_PROPERTY] system property
 * when it is set, or [DefaultKnownTransferEncodings] otherwise.
 */
internal val KnownTransferEncodings: Array<String> by lazy {
    val configured = System.getProperty(TRANSFER_ENCODINGS_PROPERTY)
        ?.split(',')
        ?.map { it.trim().lowercase() }
        ?.filter { it.isNotEmpty() }
    if (configured.isNullOrEmpty()) DefaultKnownTransferEncodings else (configured + CHUNKED_VALUE).toTypedArray()
}

/**
 * Checks that `chunked`, if present in the `Transfer-Encoding` header values, is the final transfer coding.
 */
internal fun List<String>.hasValidTransferEncoding(): Boolean {
    forEachIndexed { headerIndex, header ->
        val chunkedStart = header.indexOf(CHUNKED_VALUE)
        if (chunkedStart == -1) return@forEachIndexed

        if (chunkedStart > 0 && !header[chunkedStart - 1].isSeparator()) {
            return@forEachIndexed
        }

        val afterChunked: Int = chunkedStart + CHUNKED_VALUE.length
        if (afterChunked < header.length && !header[afterChunked].isSeparator()) {
            return@forEachIndexed
        }

        if (headerIndex != lastIndex) {
            return false
        }

        val chunkedIsNotLast = chunkedStart + CHUNKED_VALUE.length < header.length
        if (chunkedIsNotLast) {
            return false
        }
    }

    return true
}

private fun Char.isSeparator(): Boolean = (this == ' ' || this == ',')
