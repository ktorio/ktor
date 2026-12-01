/*
* Copyright 2014-2021 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
*/

package io.ktor.server.netty

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.request.*
import io.ktor.utils.io.*
import io.netty.channel.*
import kotlinx.coroutines.*
import kotlin.coroutines.*

public abstract class NettyApplicationRequest(
    call: PipelineCall,
    override val coroutineContext: CoroutineContext,
    public val context: ChannelHandlerContext,
    requestBodyChannel: ByteReadChannel,
    protected val uri: String,
    internal val keepAlive: Boolean
) : BaseApplicationRequest(call), CoroutineScope {

    @OptIn(InternalAPI::class)
    public final override val queryParameters: Parameters by lazy(LazyThreadSafetyMode.NONE) {
        val queryStartIndex = uri.indexOf('?').takeIf { it != -1 } ?: return@lazy Parameters.Empty
        try {
            parseQueryString(uri, startIndex = queryStartIndex + 1).withEmptyStringForValuelessKeys()
        } catch (cause: URLDecodeException) {
            throw BadRequestException("Url decode failed for query parameters of $uri", cause)
        }
    }

    override val rawQueryParameters: Parameters by lazy(LazyThreadSafetyMode.NONE) {
        val queryStartIndex = uri.indexOf('?').takeIf { it != -1 } ?: return@lazy Parameters.Empty
        parseQueryString(uri, startIndex = queryStartIndex + 1, decode = false)
    }

    override val cookies: RequestCookies = NettyApplicationRequestCookies(this)

    override val engineReceiveChannel: ByteReadChannel = requestBodyChannel

    public fun close() {}
}
