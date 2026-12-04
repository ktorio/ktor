/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.http

import io.ktor.util.CaseInsensitiveMap
import io.ktor.util.CaseInsensitiveSet
import io.ktor.utils.io.*

private const val SMALL_QUERY_LIMIT = 128
private const val DEFAULT_QUERY_LIMIT = 1024

@InternalAPI
@Suppress("FunctionName")
public fun QueryString(
    uri: String,
    decode: Boolean = true,
    limit: Int = DEFAULT_QUERY_LIMIT
): Parameters {
    val queryStartIndex = uri.indexOf('?').takeIf { it != -1 } ?: return Parameters.Empty
    return if (uri.length - queryStartIndex - 1 < SMALL_QUERY_LIMIT) {
        QueryStringParameters(uri.substring(queryStartIndex + 1), decode, limit)
    } else {
        val pairs = QueryStringParameters(uri.substring(queryStartIndex + 1), decode, limit)
        Parameters.build {
            pairs.forEachPair { name, value ->
                if (value == null) appendAll(name, emptyList()) else append(name, value)
            }
        }.withEmptyStringForValuelessKeys()
    }
}

/**
 * A lightweight [Parameters] view over a short query string (without the leading `?`).
 *
 * It keeps only the original [query] and does not build any map: every lookup scans the string, which is cheap
 * for the small query strings that are typical for requests. Names are case-insensitive, and parameters
 * without a value (e.g., `?empty`) yield an empty string from [get].
 *
 * @param query the raw query string, without the leading `?`
 * @param decode whether names and values should be percent-decoded
 * @param limit the maximum number of `&`-separated pairs to read
 * @throws URLDecodeException if [decode] is `true` and the query contains a malformed escape sequence
 */
internal class QueryStringParameters(
    private val query: CharSequence,
    private val decode: Boolean = true,
    private val limit: Int = DEFAULT_QUERY_LIMIT
) : Parameters {

    init {
        // check values for encoding errors
        if (decode) {
            forEachParameter { _, _ -> }
        }
    }

    override val caseInsensitiveName: Boolean get() = true

    override fun get(name: String): String? {
        var emptyValue = false
        forEachParameter { paramName, value ->
            if (paramName.equals(name, ignoreCase = true)) {
                when (value) {
                    null -> emptyValue = true
                    else -> return@get value
                }
            }
        }
        return if (emptyValue) "" else null
    }

    override fun getAll(name: String): List<String>? {
        var result: MutableList<String>? = null
        forEachParameter { paramName, value ->
            if (paramName.equals(name, ignoreCase = true)) {
                val list = result ?: ArrayList<String>(2).also { result = it }
                if (value != null) list.add(value)
            }
        }
        return result
    }

    @OptIn(InternalAPI::class)
    override fun names(): Set<String> = CaseInsensitiveSet().apply {
        forEachParameter { name, _ -> add(name) }
    }

    override fun entries(): Set<Map.Entry<String, List<String>>> = grouped().entries

    /**
     * Groups values by name, merging names that differ only in case (the first spelling is kept).
     */
    private fun grouped(): Map<String, List<String>> {
        val result = CaseInsensitiveMap<MutableList<String>>()
        forEachParameter { name, value ->
            val list = result.getOrPut(name) { ArrayList(2) }
            if (value != null) list.add(value)
        }
        return result
    }

    override fun isEmpty(): Boolean {
        forEachParameter { _, _ -> return@isEmpty false }
        return true
    }

    /**
     * Calls [action] for every non-blank-named `&`-separated pair (up to [limit] pairs, blank ones included).
     * The value is `null` for pairs without `=`.
     */
    internal inline fun forEachPair(action: (name: String, value: String?) -> Unit) = forEachParameter(action)

    private inline fun forEachParameter(action: (name: String, value: String?) -> Unit) {
        val text = query.toString()
        var start = 0
        var count = 0
        while (start <= text.length && count++ < limit) {
            val end = text.indexOf('&', start)
                .let { if (it == -1) text.length else it }
            parsePair(text, start, end, action)
            start = end + 1
        }
    }

    private inline fun parsePair(text: String, start: Int, end: Int, action: (String, String?) -> Unit) {
        var equalIndex = start
        while (equalIndex < end && text[equalIndex] != '=') equalIndex++
        val hasValue = equalIndex < end

        val nameStart = skipWhitespace(text, start, equalIndex)
        val nameEnd = trimWhitespaceEnd(text, nameStart, equalIndex)
        if (nameEnd == nameStart) return

        val name = component(text, nameStart, nameEnd, plusIsSpace = true)
        if (!hasValue) return action(name, null)

        val valueStart = skipWhitespace(text, equalIndex + 1, end)
        val valueEnd = trimWhitespaceEnd(text, valueStart, end)
        action(name, component(text, valueStart, valueEnd, plusIsSpace = true))
    }

    private fun component(text: String, start: Int, end: Int, plusIsSpace: Boolean): String =
        if (decode) text.decodeURLQueryComponent(start, end, plusIsSpace) else text.substring(start, end)

    private fun skipWhitespace(text: String, start: Int, end: Int): Int {
        var index = start
        while (index < end && text[index].isWhitespace()) index++
        return index
    }

    private fun trimWhitespaceEnd(text: String, start: Int, end: Int): Int {
        var index = end
        while (index > start && text[index - 1].isWhitespace()) index--
        return index
    }

    override fun toString(): String = query.toString()
}
