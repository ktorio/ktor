/*
* Copyright 2014-2021 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
*/

package io.ktor.server.netty

import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.cio.BodyAwareRecvByteBufAllocator
import io.ktor.server.netty.http1.*
import io.ktor.server.netty.http2.*
import io.netty.buffer.ByteBuf
import io.netty.buffer.ByteBufHolder
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInitializer
import io.netty.channel.ChannelPipeline
import io.netty.channel.ChannelProgressiveFuture
import io.netty.channel.ChannelProgressiveFutureListener
import io.netty.channel.ChannelPromise
import io.netty.channel.FileRegion
import io.netty.channel.SimpleChannelInboundHandler
import io.netty.channel.socket.SocketChannel
import io.netty.handler.codec.http.HttpMessage
import io.netty.handler.codec.http.HttpServerCodec
import io.netty.handler.codec.http.HttpServerExpectContinueHandler
import io.netty.handler.codec.http.HttpServerUpgradeHandler
import io.netty.handler.codec.http2.CleartextHttp2ServerUpgradeHandler
import io.netty.handler.codec.http2.Http2CodecUtil
import io.netty.handler.codec.http2.Http2MultiplexCodec
import io.netty.handler.codec.http2.Http2MultiplexCodecBuilder
import io.netty.handler.codec.http2.Http2SecurityUtil
import io.netty.handler.codec.http2.Http2ServerUpgradeCodec
import io.netty.handler.codec.http2.Http2Settings
import io.netty.handler.flush.FlushConsolidationHandler
import io.netty.handler.ssl.ApplicationProtocolConfig
import io.netty.handler.ssl.ApplicationProtocolNames
import io.netty.handler.ssl.ApplicationProtocolNegotiationHandler
import io.netty.handler.ssl.SslContext
import io.netty.handler.ssl.SslContextBuilder
import io.netty.handler.ssl.SslHandler
import io.netty.handler.ssl.SslProvider
import io.netty.handler.ssl.SupportedCipherSuiteFilter
import io.netty.handler.timeout.IdleState
import io.netty.handler.timeout.IdleStateEvent
import io.netty.handler.timeout.IdleStateHandler
import io.netty.handler.timeout.ReadTimeoutException
import io.netty.handler.timeout.ReadTimeoutHandler
import io.netty.handler.timeout.WriteTimeoutException
import io.netty.handler.timeout.WriteTimeoutHandler
import io.netty.util.concurrent.EventExecutor
import io.netty.util.concurrent.EventExecutorGroup
import java.io.FileInputStream
import java.nio.channels.ClosedChannelException
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.TrustManagerFactory
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration

private const val HTTP2_READ_TIMEOUT_HANDLER_NAME = "http2ReadTimeout"
private const val HTTP2_WRITE_TIMEOUT_HANDLER_NAME = "http2WriteTimeout"
private const val HTTP2_IDLE_HANDLER_NAME = "http2Idle"
private const val MAX_HTTP2_RST_FRAMES_PER_WINDOW = 2_000
private const val HTTP2_RST_WINDOW_SECONDS = 10
private const val MAX_HTTP2_QUEUED_CONTROL_FRAMES = 1_000
private const val MAX_HTTP2_EMPTY_DATA_FRAMES = 2
private const val DEFAULT_MAX_PENDING_HTTP2_STREAMS = 100

private fun isEnabledLimit(limit: Int): Boolean = limit > 0 && limit < Int.MAX_VALUE

/**
 * A [ChannelInitializer] implementation that sets up the default ktor channel pipeline
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.netty.NettyChannelInitializer)
 */
public class NettyChannelInitializer internal constructor(
    private val applicationProvider: () -> Application,
    private val enginePipeline: EnginePipeline,
    private val environment: ApplicationEnvironment,
    private val resolveCallExecutor: (ChannelHandlerContext) -> EventExecutor,
    private val engineContext: CoroutineContext,
    private val userContext: CoroutineContext,
    private val connector: EngineConnectorConfig,
    private val runningLimit: Int,
    private val responseWriteTimeout: Int,
    private val requestReadTimeout: Int,
    private val httpServerCodec: () -> HttpServerCodec,
    private val channelPipelineConfig: ChannelPipeline.() -> Unit,
    private val enableHttp2: Boolean,
    private val enableH2c: Boolean,
    private val enableFlushConsolidation: Boolean,
    private val readerIdleTimeout: Int,
    private val writerIdleTimeout: Int,
    private val allIdleTimeout: Int,
    private val loadLimiter: NettyLoadLimiter,
    private val overloadQueueTimeout: Duration,
    private val maxHeaderCount: Int = 128,
    private val minResponseWriteBytesPerSecond: Int = 1024,
    private val http2MaxConcurrentStreams: Int = 100,
    private val http2MaxHeaderListSize: Int = 16 * 1024,
    private val maxPendingHttp2Streams: Int = DEFAULT_MAX_PENDING_HTTP2_STREAMS,
    private val maxConcurrentTlsHandshakes: Int = 0,
    private val tlsHandshakeTimeout: Duration = Duration.ZERO,
    private val acceptBacklog: NettyAcceptBacklog? = null,
) : ChannelInitializer<SocketChannel>() {
    private var sslContext: SslContext? = null

    @Deprecated(message = "Use the main constructor", level = DeprecationLevel.HIDDEN)
    public constructor(
        applicationProvider: () -> Application,
        enginePipeline: EnginePipeline,
        environment: ApplicationEnvironment,
        resolveCallExecutor: (ChannelHandlerContext) -> EventExecutor,
        engineContext: CoroutineContext,
        userContext: CoroutineContext,
        connector: EngineConnectorConfig,
        runningLimit: Int,
        responseWriteTimeout: Int,
        requestReadTimeout: Int,
        httpServerCodec: () -> HttpServerCodec,
        channelPipelineConfig: ChannelPipeline.() -> Unit,
        enableHttp2: Boolean,
        enableH2c: Boolean,
        enableFlushConsolidation: Boolean,
        readerIdleTimeout: Int,
        writerIdleTimeout: Int,
        allIdleTimeout: Int,
    ) : this(
        applicationProvider = applicationProvider,
        enginePipeline = enginePipeline,
        environment = environment,
        resolveCallExecutor = resolveCallExecutor,
        engineContext = engineContext,
        userContext = userContext,
        connector = connector,
        runningLimit = runningLimit,
        responseWriteTimeout = responseWriteTimeout,
        requestReadTimeout = requestReadTimeout,
        httpServerCodec = httpServerCodec,
        channelPipelineConfig = channelPipelineConfig,
        enableHttp2 = enableHttp2,
        enableH2c = enableH2c,
        enableFlushConsolidation = enableFlushConsolidation,
        readerIdleTimeout = readerIdleTimeout,
        writerIdleTimeout = writerIdleTimeout,
        allIdleTimeout = allIdleTimeout,
        loadLimiter = NettyLoadLimiter(0, 0, 0),
        overloadQueueTimeout = Duration.ZERO,
    )

    @Deprecated(
        message = "Use main constructor",
        replaceWith = ReplaceWith(
            "NettyChannelInitializer(" +
                "getRequestBodySizeEstimator, enginePipeline, environment, callEventGroup, " +
                "userContext, engineContext, connector, maxInitialLineLength, maxHeaderSize, " +
                "maxChunkSize, httpServerCodec, channelPipelineConfig, enableHttp2, enableH2c)"
        )
    )
    public constructor(
        applicationProvider: () -> Application,
        enginePipeline: EnginePipeline,
        environment: ApplicationEnvironment,
        callEventGroup: EventExecutorGroup,
        engineContext: CoroutineContext,
        userContext: CoroutineContext,
        connector: EngineConnectorConfig,
        runningLimit: Int,
        responseWriteTimeout: Int,
        requestReadTimeout: Int,
        httpServerCodec: () -> HttpServerCodec,
        channelPipelineConfig: ChannelPipeline.() -> Unit,
        enableHttp2: Boolean,
    ) : this(
        applicationProvider = applicationProvider,
        enginePipeline = enginePipeline,
        environment = environment,
        callEventGroup = callEventGroup,
        engineContext = engineContext,
        userContext = userContext,
        connector = connector,
        runningLimit = runningLimit,
        responseWriteTimeout = responseWriteTimeout,
        requestReadTimeout = requestReadTimeout,
        httpServerCodec = httpServerCodec,
        channelPipelineConfig = channelPipelineConfig,
        enableHttp2 = enableHttp2,
        enableH2c = false
    )

    @Deprecated(
        message = "Use main constructor",
        replaceWith = ReplaceWith(
            "NettyChannelInitializer(" +
                "applicationProvider, enginePipeline, environment, " +
                "callExecutorResolver(callEventGroup, false), engineContext, userContext, connector, " +
                "runningLimit, responseWriteTimeout, requestReadTimeout, httpServerCodec, " +
                "channelPipelineConfig, enableHttp2, enableH2c, false)"
        )
    )
    public constructor(
        applicationProvider: () -> Application,
        enginePipeline: EnginePipeline,
        environment: ApplicationEnvironment,
        callEventGroup: EventExecutorGroup,
        engineContext: CoroutineContext,
        userContext: CoroutineContext,
        connector: EngineConnectorConfig,
        runningLimit: Int,
        responseWriteTimeout: Int,
        requestReadTimeout: Int,
        httpServerCodec: () -> HttpServerCodec,
        channelPipelineConfig: ChannelPipeline.() -> Unit,
        enableHttp2: Boolean,
        enableH2c: Boolean,
    ) : this(
        applicationProvider = applicationProvider,
        enginePipeline = enginePipeline,
        environment = environment,
        resolveCallExecutor = callExecutorResolver(callEventGroup, false),
        engineContext = engineContext,
        userContext = userContext,
        connector = connector,
        runningLimit = runningLimit,
        responseWriteTimeout = responseWriteTimeout,
        requestReadTimeout = requestReadTimeout,
        httpServerCodec = httpServerCodec,
        channelPipelineConfig = channelPipelineConfig,
        enableHttp2 = enableHttp2,
        enableH2c = enableH2c,
        enableFlushConsolidation = false,
        readerIdleTimeout = 0,
        writerIdleTimeout = 0,
        allIdleTimeout = 0,
        loadLimiter = NettyLoadLimiter(0, 0, 0),
        overloadQueueTimeout = Duration.ZERO,
    )

    @Deprecated(
        message = "Use main constructor",
        replaceWith = ReplaceWith(
            "NettyChannelInitializer(" +
                "applicationProvider, enginePipeline, environment, resolveCallExecutor, engineContext, " +
                "userContext, connector, runningLimit, responseWriteTimeout, requestReadTimeout, " +
                "httpServerCodec, channelPipelineConfig, enableHttp2, enableH2c, enableFlushConsolidation, 0, 0, 0)"
        )
    )
    public constructor(
        applicationProvider: () -> Application,
        enginePipeline: EnginePipeline,
        environment: ApplicationEnvironment,
        resolveCallExecutor: (ChannelHandlerContext) -> EventExecutor,
        engineContext: CoroutineContext,
        userContext: CoroutineContext,
        connector: EngineConnectorConfig,
        runningLimit: Int,
        responseWriteTimeout: Int,
        requestReadTimeout: Int,
        httpServerCodec: () -> HttpServerCodec,
        channelPipelineConfig: ChannelPipeline.() -> Unit,
        enableHttp2: Boolean,
        enableH2c: Boolean,
        enableFlushConsolidation: Boolean,
    ) : this(
        applicationProvider = applicationProvider,
        enginePipeline = enginePipeline,
        environment = environment,
        resolveCallExecutor = resolveCallExecutor,
        engineContext = engineContext,
        userContext = userContext,
        connector = connector,
        runningLimit = runningLimit,
        responseWriteTimeout = responseWriteTimeout,
        requestReadTimeout = requestReadTimeout,
        httpServerCodec = httpServerCodec,
        channelPipelineConfig = channelPipelineConfig,
        enableHttp2 = enableHttp2,
        enableH2c = enableH2c,
        enableFlushConsolidation = enableFlushConsolidation,
        readerIdleTimeout = 0,
        writerIdleTimeout = 0,
        allIdleTimeout = 0,
        loadLimiter = NettyLoadLimiter(0, 0, 0),
        overloadQueueTimeout = Duration.ZERO,
    )

    init {
        if (connector is EngineSSLConnectorConfig) {

            // It is better but netty-openssl doesn't support it
//              val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
//              kmf.init(ktorConnector.keyStore, password)
//              password.fill('\u0000')

            @Suppress("UNCHECKED_CAST")
            val chain1 = connector.keyStore.getCertificateChain(connector.keyAlias).toList() as List<X509Certificate>
            val certs = chain1.toList().toTypedArray()
            val password = connector.privateKeyPassword()
            val pk = connector.keyStore.getKey(connector.keyAlias, password) as PrivateKey
            password.fill('\u0000')

            sslContext = SslContextBuilder.forServer(pk, *certs)
                .apply {
                    if (enableHttp2 && alpnProvider != null) {
                        sslProvider(alpnProvider)
                        ciphers(Http2SecurityUtil.CIPHERS, SupportedCipherSuiteFilter.INSTANCE)
                        applicationProtocolConfig(
                            ApplicationProtocolConfig(
                                ApplicationProtocolConfig.Protocol.ALPN,
                                ApplicationProtocolConfig.SelectorFailureBehavior.NO_ADVERTISE,
                                ApplicationProtocolConfig.SelectedListenerFailureBehavior.ACCEPT,
                                ApplicationProtocolNames.HTTP_2,
                                ApplicationProtocolNames.HTTP_1_1
                            )
                        )
                    }
                    connector.trustManagerFactory()?.let { this.trustManager(it) }
                }
                .build()
        }
    }

    override fun initChannel(ch: SocketChannel) {
        if (acceptBacklog?.isShedding == true) {
            shedConnection(ch)
            return
        }
        if (!loadLimiter.tryAcquireConnection()) {
            ch.close()
            return
        }
        ch.closeFuture().addListener { loadLimiter.releaseConnection() }
        BodyAwareRecvByteBufAllocator.installOn(ch)

        with(ch.pipeline()) {
            if (enableFlushConsolidation) {
                addLast(
                    "flushConsolidation",
                    FlushConsolidationHandler(
                        FlushConsolidationHandler.DEFAULT_EXPLICIT_FLUSH_AFTER_FLUSHES,
                        false
                    )
                )
            }

            when {
                connector is EngineSSLConnectorConfig -> {
                    if (!loadLimiter.tryAcquireHandshake()) {
                        ch.close()
                        return
                    }
                    val sslHandler = try {
                        val sslEngine = sslContext!!.newEngine(ch.alloc()).apply {
                            if (connector.hasTrustStore()) {
                                useClientMode = false
                                needClientAuth = true
                            }
                            connector.enabledProtocols?.let {
                                enabledProtocols = it.toTypedArray()
                            }
                        }
                        SslHandler(sslEngine).apply {
                            setHandshakeTimeout(tlsHandshakeTimeout.inWholeNanoseconds, TimeUnit.NANOSECONDS)
                        }
                    } catch (cause: Throwable) {
                        loadLimiter.releaseHandshake()
                        throw cause
                    }
                    sslHandler.handshakeFuture().addListener { loadLimiter.releaseHandshake() }
                    addLast("ssl", sslHandler)

                    if (enableHttp2 && alpnProvider != null) {
                        addLast(NegotiatedPipelineInitializer())
                    } else {
                        configurePipeline(this, ApplicationProtocolNames.HTTP_1_1)
                    }
                }

                enableHttp2 && enableH2c -> {
                    configurePipeline(this, Http2CodecUtil.HTTP_UPGRADE_PROTOCOL_NAME.toString())
                }

                else -> {
                    configurePipeline(this, ApplicationProtocolNames.HTTP_1_1)
                }
            }
        }
    }

    private fun shedConnection(channel: SocketChannel) {
        if (connector is EngineSSLConnectorConfig) {
            channel.close()
            return
        }
        channel.pipeline().addLast(NettyOverloadRejectHandler())
    }

    private fun configurePipeline(pipeline: ChannelPipeline, protocol: String) {
        when (protocol) {
            ApplicationProtocolNames.HTTP_2 -> {
                val application = applicationProvider()
                val handler = NettyHttp2Handler(
                    enginePipeline,
                    application,
                    resolveCallExecutor,
                    application.coroutineContext + userContext,
                    runningLimit,
                    loadLimiter,
                    overloadQueueTimeout,
                    maxPendingHttp2Streams,
                )

                pipeline.get(SslHandler::class.java)?.let { sslHandler ->
                    // buffering already takes place in Http2WriteCoalescingHandler
                    sslHandler.setWrapDataSize(0)
                    pipeline.addLast(Http2WriteCoalescingHandler())
                }
                addHttp2TimeoutHandlers(pipeline, handler)
                pipeline.addLast(createHttp2MultiplexCodec(handler))
                // Swallow connection-level Http2Frame messages (e.g. SETTINGS, PING, GOAWAY) that the
                // Http2MultiplexCodec forwards down the parent pipeline. Without this, those frames
                // would reach Netty's tail handler and trigger "Discarded inbound message" warnings.
                pipeline.addLast(NettyHttp2ConnectionSink)
                pipeline.channel().closeFuture().addListener {
                    handler.onConnectionClose()
                }
                channelPipelineConfig(pipeline)
            }

            Http2CodecUtil.HTTP_UPGRADE_PROTOCOL_NAME.toString() -> {
                val application = applicationProvider()
                val handler = NettyHttp2Handler(
                    enginePipeline,
                    application,
                    resolveCallExecutor,
                    application.coroutineContext + userContext,
                    runningLimit,
                    loadLimiter,
                    overloadQueueTimeout,
                    maxPendingHttp2Streams,
                )

                val multiplexHandler = createHttp2MultiplexCodec(handler)

                val codec = httpServerCodec()

                val upgradeHandler = HttpServerUpgradeHandler(codec) {
                    Http2ServerUpgradeCodec(multiplexHandler)
                }

                val cleartextHttp2ServerUpgradeHandler = CleartextHttp2ServerUpgradeHandler(
                    codec,
                    upgradeHandler,
                    multiplexHandler
                )

                addHttp2TimeoutHandlers(pipeline, handler)
                pipeline.addLast("framingValidator", NettyHttp1FramingValidator(isHttp2PrefaceAllowed = true))
                pipeline.addLast("cleartextUpgradeHandler", cleartextHttp2ServerUpgradeHandler)
                // Swallow connection-level Http2Frame messages (e.g. SETTINGS, PING, GOAWAY) once the
                // connection has been upgraded to HTTP/2 and the multiplex codec is forwarding them down
                // the parent pipeline. Without this, those frames would reach Netty's tail handler and
                // trigger "Discarded inbound message" warnings. For requests that remain HTTP/1.1, this
                // sink is a no-op.
                pipeline.addLast(NettyHttp2ConnectionSink)

                // autoRelease = false: channelRead0 always forwards msg via fireChannelRead without
                // retaining it first, so the default auto-release would drop its refCnt a second time.
                pipeline.addLast(object : SimpleChannelInboundHandler<HttpMessage>(false) {
                    @Throws(Exception::class)
                    override fun channelRead0(ctx: ChannelHandlerContext, msg: HttpMessage) {
                        val pipe = ctx.pipeline()
                        removeHttp2TimeoutHandlers(pipe)

                        val http1handler = NettyHttp1Handler(
                            applicationProvider,
                            enginePipeline,
                            environment,
                            resolveCallExecutor,
                            engineContext,
                            userContext,
                            runningLimit,
                            loadLimiter,
                            overloadQueueTimeout,
                            maxHeaderCount
                        )

                        if (requestReadTimeout > 0) {
                            pipe.addAfter(ctx.name(), "readTimeout", KtorReadTimeoutHandler(requestReadTimeout))
                            pipe.addAfter("readTimeout", "continue", HttpServerExpectContinueHandler())
                        } else {
                            pipe.addAfter(ctx.name(), "continue", HttpServerExpectContinueHandler())
                        }
                        pipe.addAfter("continue", "timeout", WriteTimeoutHandler(responseWriteTimeout))
                        val idleHandler = idleStateHandler(http1handler::hasActiveCalls)
                        if (idleHandler != null) {
                            pipe.addAfter("timeout", "idle", idleHandler)
                            pipe.addAfter("idle", "http1", http1handler)
                        } else {
                            pipe.addAfter("timeout", "http1", http1handler)
                        }
                        pipe.remove(upgradeHandler)
                        pipe.remove(ctx.name())

                        ctx.fireChannelActive()
                        ctx.fireChannelRead(msg)
                    }
                })

                pipeline.channel().closeFuture().addListener {
                    handler.onConnectionClose()
                }
                channelPipelineConfig(pipeline)
            }

            ApplicationProtocolNames.HTTP_1_1 -> {
                val handler = NettyHttp1Handler(
                    applicationProvider,
                    enginePipeline,
                    environment,
                    resolveCallExecutor,
                    engineContext,
                    userContext,
                    runningLimit,
                    loadLimiter,
                    overloadQueueTimeout,
                    maxHeaderCount
                )

                with(pipeline) {
                    //                    addLast(LoggingHandler(LogLevel.WARN))
                    if (requestReadTimeout > 0) {
                        addLast("readTimeout", KtorReadTimeoutHandler(requestReadTimeout))
                    }
                    addLast("framingValidator", NettyHttp1FramingValidator())
                    addLast("codec", httpServerCodec())
                    addLast("continue", HttpServerExpectContinueHandler())
                    addLast("timeout", WriteTimeoutHandler(responseWriteTimeout))
                    idleStateHandler(handler::hasActiveCalls)?.let { addLast("idle", it) }
                    addLast("http1", handler)
                    channelPipelineConfig()
                }

                pipeline.context("codec").fireChannelActive()
            }

            else -> {
                environment.log.error("Unsupported protocol $protocol")
                pipeline.close()
            }
        }
    }

    private fun EngineSSLConnectorConfig.hasTrustStore() = trustStore != null || trustStorePath != null

    private fun EngineSSLConnectorConfig.trustManagerFactory(): TrustManagerFactory? {
        val trustStore = trustStore ?: trustStorePath?.let { file ->
            FileInputStream(file).use { fis ->
                KeyStore.getInstance(KeyStore.getDefaultType()).also { it.load(fis, null) }
            }
        }
        return trustStore?.let { store ->
            TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).also { it.init(store) }
        }
    }

    private inner class NegotiatedPipelineInitializer :
        ApplicationProtocolNegotiationHandler(ApplicationProtocolNames.HTTP_1_1) {
        override fun configurePipeline(ctx: ChannelHandlerContext, protocol: String) =
            configurePipeline(ctx.pipeline(), protocol)

        override fun handshakeFailure(ctx: ChannelHandlerContext, cause: Throwable?) {
            if (cause is ClosedChannelException) {
                // connection closed during TLS handshake: there is no need to log it
                ctx.close()
            } else {
                super.handshakeFailure(ctx, cause)
            }
        }
    }

    private fun idleStateHandler(hasActiveCalls: () -> Boolean): NettyIdleStateHandler? {
        if (
            readerIdleTimeout <= 0 && writerIdleTimeout <= 0 && allIdleTimeout <= 0 &&
            !isEnabledWriteRateLimit(minResponseWriteBytesPerSecond)
        ) {
            return null
        }
        return NettyIdleStateHandler(
            readerIdleTimeout,
            writerIdleTimeout,
            allIdleTimeout,
            minResponseWriteBytesPerSecond,
            hasActiveCalls = hasActiveCalls
        )
    }

    private fun addHttp2TimeoutHandlers(pipeline: ChannelPipeline, handler: NettyHttp2Handler) {
        if (requestReadTimeout > 0) {
            pipeline.addLast(HTTP2_READ_TIMEOUT_HANDLER_NAME, KtorReadTimeoutHandler(requestReadTimeout))
        }
        pipeline.addLast(HTTP2_WRITE_TIMEOUT_HANDLER_NAME, WriteTimeoutHandler(responseWriteTimeout))
        idleStateHandler(handler::hasActiveCalls)?.let { pipeline.addLast(HTTP2_IDLE_HANDLER_NAME, it) }
    }

    private fun removeHttp2TimeoutHandlers(pipeline: ChannelPipeline) {
        pipeline.context(HTTP2_READ_TIMEOUT_HANDLER_NAME)?.let { pipeline.remove(it.handler()) }
        pipeline.context(HTTP2_WRITE_TIMEOUT_HANDLER_NAME)?.let { pipeline.remove(it.handler()) }
        pipeline.context(HTTP2_IDLE_HANDLER_NAME)?.let { pipeline.remove(it.handler()) }
    }

    private fun createHttp2MultiplexCodec(handler: NettyHttp2Handler): Http2MultiplexCodec {
        val settings = Http2Settings()
        val maxConcurrentStreams = if (isEnabledLimit(http2MaxConcurrentStreams)) {
            http2MaxConcurrentStreams.toLong()
        } else {
            Int.MAX_VALUE.toLong()
        }
        val maxHeaderListSize = if (isEnabledLimit(http2MaxHeaderListSize)) {
            http2MaxHeaderListSize.toLong()
        } else {
            Int.MAX_VALUE.toLong()
        }
        settings.maxConcurrentStreams(maxConcurrentStreams)
        settings.maxHeaderListSize(maxHeaderListSize)

        return Http2MultiplexCodecBuilder.forServer(handler)
            .initialSettings(settings)
            .decoderEnforceMaxRstFramesPerWindow(MAX_HTTP2_RST_FRAMES_PER_WINDOW, HTTP2_RST_WINDOW_SECONDS)
            .encoderEnforceMaxRstFramesPerWindow(MAX_HTTP2_RST_FRAMES_PER_WINDOW, HTTP2_RST_WINDOW_SECONDS)
            .encoderEnforceMaxQueuedControlFrames(MAX_HTTP2_QUEUED_CONTROL_FRAMES)
            .decoderEnforceMaxConsecutiveEmptyDataFrames(MAX_HTTP2_EMPTY_DATA_FRAMES)
            .build()
    }

    public companion object {
        internal val alpnProvider by lazy { findAlpnProvider() }

        private fun findAlpnProvider(): SslProvider? {
            try {
                if (SslProvider.isAlpnSupported(SslProvider.OPENSSL)) {
                    return SslProvider.OPENSSL
                }
            } catch (_: Throwable) {
            }

            try {
                if (SslProvider.isAlpnSupported(SslProvider.JDK)) {
                    return SslProvider.JDK
                }
            } catch (_: Throwable) {
            }

            return null
        }
    }
}

internal class KtorReadTimeoutHandler(requestReadTimeout: Int) : ReadTimeoutHandler(requestReadTimeout) {
    private var closed = false

    override fun readTimedOut(ctx: ChannelHandlerContext?) {
        if (!closed) {
            ctx?.fireExceptionCaught(ReadTimeoutException.INSTANCE)
            closed = true
        }
    }
}

internal class NettyIdleStateHandler(
    readerIdleTimeoutSeconds: Int,
    writerIdleTimeoutSeconds: Int,
    allIdleTimeoutSeconds: Int,
    private val minWriteBytesPerSecond: Int = 0,
    private val writeRateWindowSeconds: Long = DEFAULT_WRITE_RATE_WINDOW_SECONDS,
    private val hasActiveCalls: () -> Boolean,
) : IdleStateHandler(
    true,
    readerIdleTimeoutSeconds.toLong(),
    writerIdleTimeoutSeconds.toLong(),
    allIdleTimeoutSeconds.toLong(),
    TimeUnit.SECONDS
) {
    private val writeRateWindowNanos = TimeUnit.SECONDS.toNanos(writeRateWindowSeconds)
    private var completedWriteBytes = 0L
    private var pendingResponseBytes = 0L
    private var writeRateTask: ScheduledFuture<*>? = null
    private var writeRateWindowStartedBytes = 0L
    private var writeRateWindowStartedNanos = 0L

    init {
        require(writeRateWindowSeconds > 0)
    }

    override fun write(ctx: ChannelHandlerContext, msg: Any, promise: ChannelPromise) {
        val messageSize = messageSize(msg)
        if (!isEnabledWriteRateLimit(minWriteBytesPerSecond) || messageSize == 0L || promise.isVoid) {
            ctx.write(msg, promise)
            return
        }

        if (pendingResponseBytes == 0L) {
            startWriteRateWindow(ctx)
            scheduleWriteRateCheck(ctx, writeRateWindowNanos)
        }
        pendingResponseBytes += messageSize

        val progressivePromise = ctx.newProgressivePromise()
        progressivePromise.addListener(WriteProgressListener(messageSize, promise))
        ctx.write(msg, progressivePromise)
    }

    private inner class WriteProgressListener(
        private val messageSize: Long,
        private val promise: ChannelPromise
    ) : ChannelProgressiveFutureListener {
        private var reportedProgress = 0L

        override fun operationProgressed(future: ChannelProgressiveFuture, progress: Long, total: Long) {
            if (progress <= reportedProgress) return
            completedWriteBytes += progress - reportedProgress
            reportedProgress = progress
        }

        override fun operationComplete(future: ChannelProgressiveFuture) {
            pendingResponseBytes -= messageSize
            if (future.isSuccess) {
                promise.trySuccess()
            } else {
                promise.tryFailure(future.cause())
            }
        }
    }

    private fun startWriteRateWindow(ctx: ChannelHandlerContext) {
        writeRateWindowStartedBytes = completedWriteBytes
        writeRateWindowStartedNanos = ctx.executor().ticker().nanoTime()
    }

    override fun handlerRemoved(ctx: ChannelHandlerContext) {
        writeRateTask?.cancel(false)
        writeRateTask = null
        super.handlerRemoved(ctx)
    }

    override fun channelIdle(ctx: ChannelHandlerContext, evt: IdleStateEvent) {
        val pendingBytes = ctx.channel().unsafe().outboundBuffer()?.totalPendingWriteBytes() ?: 0
        when (evt.state()) {
            IdleState.WRITER_IDLE -> if (!evt.isFirst && pendingBytes > 0) {
                ctx.fireExceptionCaught(WriteTimeoutException.INSTANCE)
            }

            // A finished call can still have response bytes in the outbound buffer
            IdleState.READER_IDLE -> if (!hasActiveCalls() && pendingBytes == 0L) ctx.close()

            IdleState.ALL_IDLE -> if (pendingBytes == 0L) ctx.close()

            null -> {}
        }
    }

    private fun scheduleWriteRateCheck(ctx: ChannelHandlerContext, delayNanos: Long) {
        if (writeRateTask != null) return
        writeRateTask = ctx.executor().schedule({
            writeRateTask = null
            checkWriteRate(ctx)
        }, delayNanos, TimeUnit.NANOSECONDS)
    }

    private fun checkWriteRate(ctx: ChannelHandlerContext) {
        if (!ctx.channel().isActive || pendingResponseBytes == 0L) return

        val elapsedNanos = ctx.executor().ticker().nanoTime() - writeRateWindowStartedNanos
        if (elapsedNanos < writeRateWindowNanos) {
            scheduleWriteRateCheck(ctx, writeRateWindowNanos - elapsedNanos)
            return
        }

        val transferredBytes = completedWriteBytes - writeRateWindowStartedBytes
        val minimumBytes = minWriteBytesPerSecond.toLong() * elapsedNanos / TimeUnit.SECONDS.toNanos(1)
        if (transferredBytes < minimumBytes) {
            ctx.fireExceptionCaught(WriteTimeoutException.INSTANCE)
            return
        }

        startWriteRateWindow(ctx)
        scheduleWriteRateCheck(ctx, writeRateWindowNanos)
    }

    private fun messageSize(message: Any): Long = when (message) {
        is ByteBuf -> message.readableBytes().toLong()
        is ByteBufHolder -> message.content().readableBytes().toLong()
        is FileRegion -> message.count()
        else -> 0
    }

    private companion object {
        private const val DEFAULT_WRITE_RATE_WINDOW_SECONDS = 10L
    }
}

private fun isEnabledWriteRateLimit(bytesPerSecond: Int): Boolean = bytesPerSecond > 0 && bytesPerSecond < Int.MAX_VALUE
