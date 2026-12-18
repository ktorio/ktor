/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.engine

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*

internal const val STRICT_HOST_HEADER_PROPERTY = "ktor.deployment.strictHostHeader"

private const val HTTP_1_1 = "HTTP/1.1"

private val HOST_HEADER_FORBIDDEN_CHARACTERS = setOf('/', '?', '#', '@', ',')

// Engines validate the Host header with different strictness, so keep the check here
// to guarantee the same behaviour for every engine.
internal fun ApplicationCall.hasValidHostHeader(strict: Boolean): Boolean {
    val hostHeaders = request.headers.getAll(HttpHeaders.Host)

    if (hostHeaders != null && hostHeaders.size > 1) return false
    if (!strict) return true

    val host = hostHeaders?.singleOrNull()
    if (host == null) return request.httpVersion != HTTP_1_1

    return isValidHostHeader(host)
}

internal fun isValidHostHeader(value: String): Boolean {
    if (value.isEmpty()) return false

    val hasInvalidCharacter = value.any {
        it in HOST_HEADER_FORBIDDEN_CHARACTERS || it.isWhitespace() || it.code < 0x20 || it.code == 0x7f
    }
    if (hasInvalidCharacter) return false

    if (value.startsWith("[")) {
        val closingBracket = value.indexOf(']')
        if (closingBracket <= 1) return false

        val literal = value.substring(0, closingBracket + 1)
        if (!isValidIpLiteral(literal)) return false

        val remainder = value.substring(closingBracket + 1)
        return remainder.isEmpty() || (remainder.startsWith(':') && remainder.substring(1).isValidPort())
    }

    val colonIndex = value.indexOf(':')
    if (colonIndex != value.lastIndexOf(':')) return false

    val host = if (colonIndex == -1) value else value.substring(0, colonIndex)
    if (host.isEmpty() || !isValidRegName(host)) return false

    return colonIndex == -1 || value.substring(colonIndex + 1).isValidPort()
}

internal fun isValidIpLiteral(literal: String): Boolean {
    if (literal.length < 3 || !literal.startsWith('[') || !literal.endsWith(']')) return false

    val value = literal.substring(1, literal.length - 1)
    if (value.isEmpty()) return false

    return isValidIpv6(value) || isValidIpvFuture(value)
}

private fun isValidIpv6(value: String): Boolean {
    val zoneIndex = value.indexOf('%')
    val address = if (zoneIndex == -1) value else value.substring(0, zoneIndex)
    if (zoneIndex != -1 && !isValidZoneId(value.substring(zoneIndex + 1))) return false
    if (address.isEmpty()) return false

    val compressionIndex = address.indexOf("::")
    if (compressionIndex >= 0) {
        if (address.indexOf("::", compressionIndex + 2) >= 0) return false

        val leftGroups = countIpv6Groups(address.substring(0, compressionIndex), allowIpv4 = false) ?: return false
        val rightGroups = countIpv6Groups(address.substring(compressionIndex + 2), allowIpv4 = true) ?: return false

        return leftGroups + rightGroups < 8
    }

    return countIpv6Groups(address, allowIpv4 = true) == 8
}

private fun countIpv6Groups(value: String, allowIpv4: Boolean): Int? {
    if (value.isEmpty()) return 0

    var groups = 0
    val parts = value.split(':')
    for ((index, part) in parts.withIndex()) {
        if (part.isEmpty()) return null

        if (index == parts.lastIndex && part.contains('.')) {
            if (!allowIpv4 || !isValidIpv4(part)) return null
            groups += 2
        } else {
            if (part.length !in 1..4 || part.any { it.digitToIntOrNull(16) == null }) return null
            groups += 1
        }
    }
    return groups
}

private fun isValidIpv4(value: String): Boolean {
    val parts = value.split('.')
    if (parts.size != 4) return false

    return parts.all { part ->
        if (part.isEmpty() || part.length > 3 || part.any { it !in '0'..'9' }) return@all false
        if (part.length > 1 && part[0] == '0') return@all false
        part.toInt() <= 255
    }
}

private fun isValidZoneId(value: String): Boolean {
    // RFC 6874 encodes the zone separator as "%25"; also accept the plain "%"
    // form commonly sent in Host headers. The zone itself must be non-empty and
    // consist of unreserved characters and valid percent-encodings.
    val zone = value.removePrefix("25")
    if (zone.isEmpty()) return false

    var index = 0
    while (index < zone.length) {
        if (zone[index] == '%') {
            if (index + 2 >= zone.length) return false
            if (zone[index + 1].digitToIntOrNull(16) == null) return false
            if (zone[index + 2].digitToIntOrNull(16) == null) return false
            index += 3
        } else {
            if (!zone[index].isUnreserved()) return false
            index += 1
        }
    }
    return true
}

private fun isValidIpvFuture(value: String): Boolean {
    if (value.firstOrNull()?.lowercaseChar() != 'v') return false

    val dotIndex = value.indexOf('.')
    if (dotIndex <= 1 || dotIndex == value.lastIndex) return false

    if (value.substring(1, dotIndex).any { it.digitToIntOrNull(16) == null }) return false

    return value.substring(dotIndex + 1).all { it.isUnreserved() || it.isSubDelimiter() || it == ':' }
}

private fun isValidRegName(value: String): Boolean {
    var index = 0
    while (index < value.length) {
        when (val char = value[index]) {
            '%' -> {
                if (index + 2 >= value.length) return false
                if (value[index + 1].digitToIntOrNull(16) == null) return false
                if (value[index + 2].digitToIntOrNull(16) == null) return false
                index += 3
            }

            else -> {
                if (!char.isUnreserved() && !char.isSubDelimiter()) return false
                index += 1
            }
        }
    }
    return true
}

private fun Char.isUnreserved(): Boolean =
    this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9' || this in "-._~"

private fun Char.isSubDelimiter(): Boolean = this in "!\$&'()*+;="

internal fun String.isValidPort(): Boolean =
    isNotEmpty() && all { it in '0'..'9' } && toIntOrNull()?.let { it in 1..65535 } == true
