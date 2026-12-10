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

    private var cachedQueryParameters: Parameters? = null

    @OptIn(InternalAPI::class)
    public final override val queryParameters: Parameters
        get() = cachedQueryParameters ?: try {
            QueryString(uri, decode = true).also { cachedQueryParameters = it }
        } catch (cause: URLDecodeException) {
            throw BadRequestException("Url decode failed for query parameters of $uri", cause)
        }

    private var cachedRawQueryParameters: Parameters? = null

    @OptIn(InternalAPI::class)
    override val rawQueryParameters: Parameters
        get() = cachedRawQueryParameters ?: QueryString(uri, decode = false).also { cachedRawQueryParameters = it }

    private var cachedCookies: RequestCookies? = null

    override val cookies: RequestCookies
        get() = cachedCookies ?: NettyApplicationRequestCookies(this).also { cachedCookies = it }

    override val engineReceiveChannel: ByteReadChannel = requestBodyChannel

    public fun close() {}
}
