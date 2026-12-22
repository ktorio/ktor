/*
 * Copyright 2014-2019 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.netty

import io.ktor.server.config.*
import io.ktor.server.engine.*
import io.ktor.utils.io.ExperimentalKtorApi
import kotlin.time.Duration

/**
 * Netty engine
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.netty.EngineMain)
 */
public object EngineMain {
    /**
     * Main function for starting EngineMain with Netty
     * Creates an embedded Netty application with an environment built from command line arguments.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.netty.EngineMain.main)
     */
    @JvmStatic
    public fun main(args: Array<String>) {
        val server = createServer(args)
        server.start(true)
    }

    /**
     * Creates an instance of the embedded Netty server without starting it.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.netty.EngineMain.createServer)
     *
     * @param args Command line arguments for configuring the server.
     * @return An instance of [EmbeddedServer] with the specified configuration.
     */
    public fun createServer(
        args: Array<String>
    ): EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration> {
        val config = CommandLineConfig(args)
        return EmbeddedServer(config.rootConfig, Netty) {
            takeFrom(config.engineConfig)
            loadConfiguration(config.rootConfig.environment.config)
        }
    }

    @OptIn(ExperimentalKtorApi::class)
    internal fun NettyApplicationEngine.Configuration.loadConfiguration(config: ApplicationConfig) {
        val deploymentConfig = config.config("ktor.deployment")
        loadCommonConfiguration(deploymentConfig)
        deploymentConfig.propertyOrNull("runningLimit")?.getString()?.toInt()?.let {
            runningLimit = it
        }
        deploymentConfig.propertyOrNull("maxConnections")?.getString()?.toInt()?.let {
            maxConnections = it
        }
        deploymentConfig.propertyOrNull("maxConcurrentCalls")?.getString()?.toInt()?.let {
            maxConcurrentCalls = it
        }
        deploymentConfig.propertyOrNull("overloadQueueTimeout")?.getString()?.let {
            overloadQueueTimeout = Duration.parse(it)
        }
        deploymentConfig.propertyOrNull("acceptQueueTimeout")?.getString()?.let {
            acceptQueueTimeout = Duration.parse(it)
        }
        deploymentConfig.propertyOrNull("maxHeaderCount")?.getString()?.toInt()?.let {
            maxHeaderCount = it
        }
        deploymentConfig.propertyOrNull("minResponseWriteBytesPerSecond")?.getString()?.toInt()?.let {
            minResponseWriteBytesPerSecond = it
        }
        deploymentConfig.propertyOrNull("http2MaxConcurrentStreams")?.getString()?.toInt()?.let {
            http2MaxConcurrentStreams = it
        }
        deploymentConfig.propertyOrNull("http2MaxHeaderListSize")?.getString()?.toInt()?.let {
            http2MaxHeaderListSize = it
        }
        deploymentConfig.propertyOrNull("maxConcurrentTlsHandshakes")?.getString()?.toInt()?.let {
            maxConcurrentTlsHandshakes = it
        }
        deploymentConfig.propertyOrNull("tlsHandshakeTimeout")?.getString()?.let {
            tlsHandshakeTimeout = Duration.parse(it)
        }
        deploymentConfig.propertyOrNull("shareWorkGroup")?.getString()?.toBoolean()?.let {
            shareWorkGroup = it
        }
        deploymentConfig.propertyOrNull("responseWriteTimeoutSeconds")?.getString()?.toInt()?.let {
            responseWriteTimeoutSeconds = it
        }
        deploymentConfig.propertyOrNull("requestReadTimeoutSeconds")?.getString()?.toInt()?.let {
            requestReadTimeoutSeconds = it
        }
        deploymentConfig.propertyOrNull("readerIdleTimeoutSeconds")?.getString()?.toInt()?.let {
            readerIdleTimeoutSeconds = it
        }
        deploymentConfig.propertyOrNull("writerIdleTimeoutSeconds")?.getString()?.toInt()?.let {
            writerIdleTimeoutSeconds = it
        }
        deploymentConfig.propertyOrNull("allIdleTimeoutSeconds")?.getString()?.toInt()?.let {
            allIdleTimeoutSeconds = it
        }
        deploymentConfig.propertyOrNull("tcpKeepAlive")?.getString()?.toBoolean()?.let {
            tcpKeepAlive = it
        }
        deploymentConfig.propertyOrNull("maxInitialLineLength")?.getString()?.toInt()?.let {
            maxInitialLineLength = it
        }
        deploymentConfig.propertyOrNull("maxHeaderSize")?.getString()?.toInt()?.let {
            maxHeaderSize = it
        }
        deploymentConfig.propertyOrNull("maxChunkSize")?.getString()?.toInt()?.let {
            maxChunkSize = it
        }
        deploymentConfig.propertyOrNull("enableHttp2")?.getString()?.toBoolean()?.let {
            enableHttp2 = it
        }
        deploymentConfig.propertyOrNull("enableH2c")?.getString()?.toBoolean()?.let {
            enableH2c = it
        }
    }
}
