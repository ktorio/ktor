/*
 * Copyright 2014-2019 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.cio

import io.ktor.http.*
import io.ktor.http.cio.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.request.*
import io.ktor.util.network.*
import io.ktor.utils.io.*

internal class CIOApplicationRequest(
    call: PipelineCall,
    remoteAddress: NetworkAddress?,
    localAddress: NetworkAddress?,
    private val input: ByteReadChannel,
    private val request: Request
) : BaseApplicationRequest(call) {
    override val cookies: RequestCookies by lazy { RequestCookies(this) }

    override val engineReceiveChannel: ByteReadChannel = input

    override var engineHeaders: Headers = CIOHeaders(request.headers)

    @OptIn(InternalAPI::class)
    override val queryParameters: Parameters by lazy {
        encodeParameters(rawQueryParameters).withEmptyStringForValuelessKeys()
    }

    override val rawQueryParameters: Parameters by lazy {
        val uri = request.uri.toString()
        val queryStartIndex = uri.indexOf('?').takeIf { it != -1 } ?: return@lazy Parameters.Empty
        parseQueryString(uri, startIndex = queryStartIndex + 1, decode = false)
    }

    private val target = parseRequestTarget(request.uri.toString())

    override val local: RequestConnectionPoint = CIOConnectionPoint(
        remoteAddress,
        localAddress,
        request.version.toString(),
        target.uri,
        target.authority ?: request.headers[HttpHeaders.Host]?.toString(),
        HttpMethod.parse(request.method.value)
    )

    internal fun release() {
        request.release()
    }
}

internal class CIOConnectionPoint(
    private val remoteNetworkAddress: NetworkAddress?,
    private val localNetworkAddress: NetworkAddress?,
    override val version: String,
    override val uri: String,
    private val hostHeaderValue: String?,
    override val method: HttpMethod
) : RequestConnectionPoint {
    override val scheme: String
        get() = "http"

    private val defaultPort = URLProtocol.createOrDefault(scheme).defaultPort

    @Deprecated("Use localPort or serverPort instead")
    override val host: String
        get() = localNetworkAddress?.hostname
            ?: hostHeaderValue?.substringBefore(":")
            ?: "localhost"

    @Deprecated("Use localPort or serverPort instead")
    override val port: Int
        get() = localNetworkAddress?.port
            ?: hostHeaderValue?.substringAfter(":", "80")?.toInt()
            ?: 80

    override val localPort: Int
        get() = localNetworkAddress?.port ?: defaultPort

    override val serverPort: Int
        get() = hostHeaderValue
            ?.substringAfterLast(":", defaultPort.toString())?.toInt()
            ?: localPort

    override val localHost: String
        get() = localNetworkAddress?.hostname ?: "localhost"

    override val serverHost: String
        get() = hostHeaderValue?.substringBeforeLast(":") ?: localHost

    override val localAddress: String
        get() = localNetworkAddress?.address ?: "localhost"

    override val remoteHost: String
        get() = remoteNetworkAddress?.hostname ?: "unknown"

    override val remotePort: Int
        get() = remoteNetworkAddress?.port ?: 0

    override val remoteAddress: String
        get() = remoteNetworkAddress?.address ?: "unknown"

    override fun toString(): String =
        "CIOConnectionPoint(uri=$uri, method=$method, version=$version, localAddress=$localAddress, " +
            "localPort=$localPort, remoteAddress=$remoteAddress, remotePort=$remotePort)"
}

/**
 * A request target split into [uri] (path and query) and [authority], which is present only in absolute-form,
 * e.g. `http://host:8080/path?a=b`. The authority takes precedence over the `Host` header (RFC 9112, section 3.2.2)
 * and always contains a port, which defaults to the one of the target's scheme.
 */
private class RequestTarget(val uri: String, val authority: String?)

private fun parseRequestTarget(target: String): RequestTarget {
    val defaultPort = when {
        target.startsWith("http://", ignoreCase = true) -> URLProtocol.HTTP.defaultPort
        target.startsWith("https://", ignoreCase = true) -> URLProtocol.HTTPS.defaultPort
        else -> return RequestTarget(target, authority = null)
    }

    val authorityAndUri = target.substringAfter("://")
    val authority = authorityAndUri.substringBefore('/').substringBefore('?')
    val uri = authorityAndUri.removePrefix(authority)
    val hostAndPort = authority.substringAfterLast('@').removeSuffix(":")
    // Colons inside the brackets belong to an IPv6 address
    val hasPort = ':' in hostAndPort.substringAfterLast(']')
    return RequestTarget(
        uri = if (uri.startsWith('/')) uri else "/$uri",
        authority = when {
            hostAndPort.isEmpty() -> null
            hasPort -> hostAndPort
            else -> "$hostAndPort:$defaultPort"
        }
    )
}
