/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.netty

import io.ktor.http.*
import io.netty.handler.codec.Headers as NettyHeaders

/**
 * A [Headers] view over Netty HTTP/2 or HTTP/3 headers, hiding pseudo-headers (those starting with `:`).
 * Header names are lowercase in multiplexed protocols, so lookups are normalized accordingly.
 */
internal class NettyApplicationMultiplexedRequestHeaders(
    private val headers: NettyHeaders<CharSequence, CharSequence, *>
) : Headers {
    override val caseInsensitiveName: Boolean get() = true

    private fun String.normalized(): String = lowercase()

    private fun isPseudo(name: CharSequence): Boolean = name.isNotEmpty() && name[0] == ':'

    override fun get(name: String): String? = headers.get(name.normalized())?.toString()

    override fun contains(name: String): Boolean = headers.contains(name.normalized())

    override fun contains(name: String, value: String): Boolean =
        headers.getAll(name.normalized()).any { it.toString().equals(value, ignoreCase = true) }

    override fun getAll(name: String): List<String>? =
        headers.getAll(name.normalized()).map { it.toString() }.takeIf { it.isNotEmpty() }

    override fun names(): Set<String> {
        val result = LinkedHashSet<String>()
        headers.names().forEach { if (!isPseudo(it)) result.add(it.toString()) }
        return result
    }

    override fun entries(): Set<Map.Entry<String, List<String>>> =
        names().mapTo(LinkedHashSet()) { name ->
            object : Map.Entry<String, List<String>> {
                override val key: String get() = name
                override val value: List<String> get() = headers.getAll(name).map { it.toString() }
            }
        }

    override fun forEach(body: (String, List<String>) -> Unit) {
        names().forEach { body(it, headers.getAll(it).map { v -> v.toString() }) }
    }

    override fun isEmpty(): Boolean = names().isEmpty()
}
