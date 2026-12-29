/*
 * Copyright 2014-2019 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.engine.okhttp

import io.ktor.client.engine.*
import okhttp3.*

/**
 * A configuration for the [OkHttp] client engine.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.engine.okhttp.OkHttpConfig)
 */
public class OkHttpConfig : HttpClientEngineConfig() {

    internal var config: OkHttpClient.Builder.() -> Unit = {
        followRedirects(false)
        followSslRedirects(false)

        retryOnConnectionFailure(true)
    }

    /**
     * Allows you to specify a preconfigured [OkHttpClient] instance.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.engine.okhttp.OkHttpConfig.preconfigured)
     */
    public var preconfigured: OkHttpClient? = null

    /**
     * Specifies the size of cache that keeps recently used [OkHttpClient] instances.
     * Set this property to `0` to disable caching.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.engine.okhttp.OkHttpConfig.clientCacheSize)
     */
    public var clientCacheSize: Int = 10

    /**
     * Specifies the [WebSocket.Factory] used to create a [WebSocket] instance.
     * Otherwise, [OkHttpClient] is used directly.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.engine.okhttp.OkHttpConfig.webSocketFactory)
     */
    public var webSocketFactory: WebSocket.Factory? = null

    /**
     * Controls whether OkHttp offers per-message deflate compression for WebSocket connections.
     *
     * When `false`, the engine removes the `permessage-deflate` offer from the `Sec-WebSocket-Extensions` handshake
     * header. OkHttp adds this header after request headers are configured and rejects requests that already contain
     * it, so it cannot be controlled per request. This property has no effect when [webSocketFactory] is set.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.engine.okhttp.OkHttpConfig.webSocketCompressionEnabled)
     */
    public var webSocketCompressionEnabled: Boolean = true

    /**
     * Specifies if duplex streaming is enabled for the [OkHttpClient].
     * Setting this to `true` allows clients to send and receive data simultaneously
     * using bidirectional streaming (HTTP/2 only).
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.engine.okhttp.OkHttpConfig.duplexStreamingEnabled)
     *
     * @see [okhttp3.RequestBody.isDuplex]
     */
    public var duplexStreamingEnabled: Boolean = false

    /**
     * Specifies the [Dns] resolver used by the [OkHttpClient] to look up IP addresses for hostnames.
     * When `null`, OkHttp's default [Dns.SYSTEM] resolver is used.
     *
     * Set this to inject a custom resolver, for example to enable DNS-over-HTTPS or
     * to override host resolution in tests:
     * ```kotlin
     * install(OkHttp) {
     *     engine {
     *         dns = Dns { hostname -> listOf(InetAddress.getByName("127.0.0.1")) }
     *     }
     * }
     * ```
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.engine.okhttp.OkHttpConfig.dns)
     */
    public var dns: Dns? = null

    /**
     * Configures [OkHttpClient] using [OkHttpClient.Builder].
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.engine.okhttp.OkHttpConfig.config)
     */
    public fun config(block: OkHttpClient.Builder.() -> Unit) {
        val oldConfig = config
        config = {
            oldConfig()
            block()
        }
    }

    /**
     * Adds an [Interceptor] to the [OkHttp] client.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.engine.okhttp.OkHttpConfig.addInterceptor)
     */
    public fun addInterceptor(interceptor: Interceptor) {
        config {
            addInterceptor(interceptor)
        }
    }

    /**
     * Adds a network [Interceptor] to the [OkHttp] client.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.engine.okhttp.OkHttpConfig.addNetworkInterceptor)
     */
    public fun addNetworkInterceptor(interceptor: Interceptor) {
        config {
            addNetworkInterceptor(interceptor)
        }
    }
}
