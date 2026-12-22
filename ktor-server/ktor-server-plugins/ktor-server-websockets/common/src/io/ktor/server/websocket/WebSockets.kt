/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.websocket

import io.ktor.serialization.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.util.*
import io.ktor.util.logging.*
import io.ktor.utils.io.*
import io.ktor.websocket.*
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlin.coroutines.CoroutineContext

internal val LOGGER = KtorSimpleLogger("io.ktor.server.websocket.WebSockets")

internal expect fun defaultMaxTotalFragmentedMessageBytes(): Long

private const val DEFAULT_FRAME_CHANNEL_CAPACITY = 64

@OptIn(InternalAPI::class)
internal val FragmentBudgetKey: AttributeKey<WebSocketFragmentBudget> = AttributeKey("WebSocketFragmentBudget")

/**
 * WebSockets support plugin. It is required to be installed first before binding any websocket endpoints
 *
 * ```
 * install(WebSockets)
 *
 * install(Routing) {
 *     webSocket("/ws") {
 *          incoming.consumeForEach { ... }
 *     }
 * }
 * ```
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.websocket.WebSockets)
 *
 * @param pingIntervalMillis duration between pings or [PINGER_DISABLED] to disable pings.
 * @param timeoutMillis write/ping timeout after that a connection will be closed.
 * @param maxFrameSize maximum frame that could be received.
 * @param masking whether outgoing frames are masked. Keep it `false` on a server: RFC 6455 section 5.1 forbids
 * servers from masking frames.
 * @param extensionsConfig is configuration for WebSocket extensions.
 * @param channelsConfig configuration for the I/O channels.
 */
public class WebSockets private constructor(
    public val pingIntervalMillis: Long,
    public val timeoutMillis: Long,
    public val maxFrameSize: Long,
    public val masking: Boolean,
    public val extensionsConfig: WebSocketExtensionsConfig,
    public val contentConverter: WebsocketContentConverter?,
    public val channelsConfig: WebSocketChannelsConfig = WebSocketChannelsConfig.UNLIMITED
) : CoroutineScope {
    private val parent: CompletableJob = Job()

    public constructor(
        pingIntervalMillis: Long,
        timeoutMillis: Long,
        maxFrameSize: Long,
        masking: Boolean
    ) : this(pingIntervalMillis, timeoutMillis, maxFrameSize, masking, WebSocketExtensionsConfig(), null)

    override val coroutineContext: CoroutineContext
        get() = parent

    init {
        require(pingIntervalMillis >= 0)
        require(timeoutMillis >= 0)
        require(maxFrameSize > 0)
    }

    private fun shutdown() {
        parent.complete()
    }

    /**
     * Websockets configuration options
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.websocket.WebSockets.WebSocketOptions)
     */
    @KtorDsl
    public class WebSocketOptions {
        internal val extensionsConfig = WebSocketExtensionsConfig()

        @OptIn(InternalAPI::class)
        internal val channelsConfig = WebSocketChannelsConfig().apply {
            incoming = bounded(DEFAULT_FRAME_CHANNEL_CAPACITY)
            outgoing = bounded(DEFAULT_FRAME_CHANNEL_CAPACITY)
        }

        /**
         * Duration between pings or [PINGER_DISABLED] to disable pings
         *
         * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.websocket.WebSockets.WebSocketOptions.pingPeriodMillis)
         */
        public var pingPeriodMillis: Long = PINGER_DISABLED

        /**
         * write/ping timeout after that a connection will be closed
         *
         * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.websocket.WebSockets.WebSocketOptions.timeoutMillis)
         */
        public var timeoutMillis: Long = 15_000L

        /**
         * Maximum frame that could be received. The default is 16 MiB; set to [Long.MAX_VALUE] to disable the limit.
         *
         * The limit applies to the incoming data before any possible decompression.
         *
         * @throws IllegalArgumentException if set to zero or a negative number.
         *
         * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.websocket.WebSockets.WebSocketOptions.maxFrameSize)
         */
        public var maxFrameSize: Long = 16 * 1024 * 1024L
            set(value) {
                require(value > 0)
                field = value
            }

        /**
         * Maximum number of bytes that all sessions together may buffer for frames and fragmented messages that haven't
         * been fully received yet. [maxFrameSize] limits a single message, but not how many sessions receive one at the
         * same time.
         *
         * A session that would exceed the limit is closed with [CloseReason.Codes.TRY_AGAIN_LATER]. On the JVM the
         * default is a quarter of the maximum heap size; on other platforms it is 256 MiB. Set to [Long.MAX_VALUE]
         * to disable the limit.
         *
         * @throws IllegalArgumentException if set to zero or a negative number.
         *
         * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.websocket.WebSockets.WebSocketOptions.maxTotalFragmentedMessageBytes)
         */
        public var maxTotalFragmentedMessageBytes: Long = defaultMaxTotalFragmentedMessageBytes()
            set(value) {
                require(value > 0) { "maxTotalFragmentedMessageBytes must be positive, but was $value" }
                field = value
            }

        /**
         * Whether outgoing frames are masked.
         *
         * Keep it `false` on a server: RFC 6455 section 5.1 forbids servers from masking frames.
         * Enable it only if every peer is known to accept masked frames from a server.
         *
         * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.websocket.WebSockets.WebSocketOptions.masking)
         */
        public var masking: Boolean = false

        /**
         * A converter for serialization/deserialization
         *
         * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.websocket.WebSockets.WebSocketOptions.contentConverter)
         */
        public var contentConverter: WebsocketContentConverter? = null

        /**
         * Configuration for the incoming and outgoing [Frame] queues. Both queues hold 64 frames by default and
         * suspend producers when full. Some engines don't support suspending limited-size incoming channels — check
         * compatibility before using them.
         *
         * Caution: A bounded incoming channel with [ChannelOverflow.CLOSE] will close on overflow,
         * possibly causing exceptions for any frames received afterward.
         *
         * ```kotlin
         * channels {
         *     incoming = unlimited()
         *     outgoing = bounded(capacity = 512, onOverflow = ChannelOverflow.SUSPEND)
         * }
         * ```
         *
         * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.websocket.WebSockets.WebSocketOptions.channels)
         */
        public fun channels(block: WebSocketChannelsConfig.() -> Unit) {
            channelsConfig.apply(block)
        }

        /**
         * Configure WebSocket extensions.
         *
         * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.websocket.WebSockets.WebSocketOptions.extensions)
         */
        public fun extensions(block: WebSocketExtensionsConfig.() -> Unit) {
            extensionsConfig.apply(block)
        }
    }

    /**
     * Plugin installation object.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.websocket.WebSockets.Plugin)
     */
    public companion object Plugin : BaseApplicationPlugin<Application, WebSocketOptions, WebSockets> {
        override val key: AttributeKey<WebSockets> = AttributeKey("WebSockets")

        /**
         * Key for saving configured WebSocket extensions for the specific call.
         *
         * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.websocket.WebSockets.Plugin.EXTENSIONS_KEY)
         */
        public val EXTENSIONS_KEY: AttributeKey<List<WebSocketExtension<*>>> =
            AttributeKey("WebSocket extensions")

        @OptIn(InternalAPI::class)
        override fun install(pipeline: Application, configure: WebSocketOptions.() -> Unit): WebSockets {
            val config = WebSocketOptions().also(configure)
            with(config) {
                val webSockets = WebSockets(
                    pingPeriodMillis,
                    timeoutMillis,
                    maxFrameSize,
                    masking,
                    extensionsConfig,
                    contentConverter,
                    channelsConfig
                )
                pipeline.attributes.put(FragmentBudgetKey, WebSocketFragmentBudget(maxTotalFragmentedMessageBytes))

                pipeline.monitor.subscribe(ApplicationStopPreparing) {
                    LOGGER.trace("Shutdown WebSockets due to application stop")
                    webSockets.shutdown()
                }

                pipeline.sendPipeline.intercept(ApplicationSendPipeline.Transform) {
                    if (it !is WebSocketUpgrade) return@intercept
                }

                return webSockets
            }
        }
    }
}
