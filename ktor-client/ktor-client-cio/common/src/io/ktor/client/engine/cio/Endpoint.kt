/*
 * Copyright 2014-2024 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.engine.cio

import io.ktor.client.engine.*
import io.ktor.client.network.sockets.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.client.utils.*
import io.ktor.http.*
import io.ktor.network.sockets.*
import io.ktor.network.tls.*
import io.ktor.util.date.*
import io.ktor.util.logging.*
import io.ktor.utils.io.*
import io.ktor.utils.io.core.*
import kotlinx.atomicfu.AtomicInt
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlin.coroutines.CoroutineContext

private val LOGGER = KtorSimpleLogger("io.ktor.client.engine.cio.Endpoint")

@OptIn(InternalAPI::class)
internal class Endpoint(
    private val host: String,
    private val port: Int,
    private val proxy: ProxyConfig?,
    private val secure: Boolean,
    private val config: CIOEngineConfig,
    private val connectionFactory: ConnectionFactory,
    override val coroutineContext: CoroutineContext,
    private val onDone: () -> Unit,
    private val unixSocket: UnixSocketSettings?,
) : CoroutineScope, Closeable {
    private val lastActivity = atomic(getTimeMillis())
    private val connections: AtomicInt = atomic(0)
    private val deliveryPoint: Channel<RequestTask> = Channel()
    private val maxEndpointIdleTime: Long = 2 * config.endpoint.connectTimeout

    private val timeout = launch(coroutineContext + CoroutineName("cio-endpoint-timeout")) {
        try {
            while (true) {
                val remaining = (lastActivity.value + maxEndpointIdleTime) - getTimeMillis()
                if (remaining <= 0) {
                    break
                }

                delay(remaining)
            }
        } catch (_: Throwable) {
        } finally {
            deliveryPoint.close()
            onDone()
        }
    }

    suspend fun execute(
        request: HttpRequestData,
        callContext: CoroutineContext
    ): HttpResponseData {
        lastActivity.value = getTimeMillis()

        if (!config.pipelining || request.requiresDedicatedConnection()) {
            return makeDedicatedRequest(request, callContext)
        }

        val response = CompletableDeferred<HttpResponseData>()
        val task = RequestTask(request, response, callContext)
        try {
            makePipelineRequest(task)
            return response.await()
        } catch (cause: Throwable) {
            task.response.completeExceptionally(cause)
            throw cause
        }
    }

    private suspend fun makePipelineRequest(task: RequestTask) {
        if (deliveryPoint.trySend(task).isSuccess) return

        val connections = connections.value
        if (connections < config.endpoint.maxConnectionsPerRoute) {
            try {
                createPipeline(task.request)
            } catch (cause: Throwable) {
                task.response.completeExceptionally(cause)
                throw cause
            }
        }

        deliveryPoint.send(task)
    }

    private suspend fun makeDedicatedRequest(
        request: HttpRequestData,
        callContext: CoroutineContext
    ): HttpResponseData {
        try {
            val (address, connection) = connect(request)
            val input = connection.input
            val originOutput = connection.output

            val output = originOutput.handleHalfClosed(
                callContext,
                config.endpoint.allowHalfClose
            )

            callContext[Job]!!.invokeOnCompletion { cause ->
                val originCause = cause?.unwrapCancellationException()
                try {
                    input.cancel(originCause)
                    originOutput.close(originCause)
                    connection.socket.close()
                } catch (cause: Throwable) {
                    LOGGER.debug("An error occurred while closing connection", cause)
                } finally {
                    releaseConnection(address)
                }
            }

            val timeout = getRequestTimeout(request, config)
            setupTimeout(callContext, request, timeout)

            val requestTime = GMTDate()
            val overProxy = proxy != null

            return if (expectContinue(request.headers[HttpHeaders.Expect], request.body)) {
                processExpectContinue(request, input, output, originOutput, callContext, requestTime, overProxy)
            } else {
                writeRequest(request, output, callContext, overProxy)
                readResponse(requestTime, request, input, originOutput, callContext)
            }
        } catch (cause: Throwable) {
            throw cause.mapToKtor(request)
        }
    }

    private suspend fun processExpectContinue(
        request: HttpRequestData,
        input: ByteReadChannel,
        output: ByteWriteChannel,
        originOutput: ByteWriteChannel,
        callContext: CoroutineContext,
        requestTime: GMTDate,
        overProxy: Boolean,
    ) = withContext(callContext) {
        writeHeaders(request, output, overProxy)

        val responseReady = withTimeoutOrNull(CONTINUE_RESPONSE_TIMEOUT_MILLIS) {
            input.awaitContent()
        }

        if (responseReady != null) {
            val response = readResponse(requestTime, request, input, originOutput, callContext)
            when (response.statusCode) {
                HttpStatusCode.ExpectationFailed -> {
                    val newRequest = HttpRequestBuilder().apply {
                        takeFrom(request)
                        headers.remove(HttpHeaders.Expect)
                    }.build()
                    writeRequest(newRequest, output, callContext, overProxy)
                }

                HttpStatusCode.Continue -> {
                    writeBody(request, output, callContext)
                }

                else -> {
                    output.flushAndClose()
                    return@withContext response
                }
            }
        } else {
            writeBody(request, output, callContext)
        }

        return@withContext readResponse(requestTime, request, input, originOutput, callContext)
    }

    private suspend fun createPipeline(request: HttpRequestData) {
        val (address, connection) = connect(request)

        val pipeline = ConnectionPipeline(
            config.endpoint.keepAliveTime,
            config.endpoint.pipelineMaxSize,
            connection,
            proxy != null,
            deliveryPoint,
            coroutineContext
        )

        pipeline.pipelineContext.invokeOnCompletion { releaseConnection(address) }
    }

    @Suppress("UNUSED_EXPRESSION")
    private suspend fun connect(requestData: HttpRequestData): Pair<SocketAddress, Connection> {
        val connectAttempts = config.endpoint.connectAttempts
        val (connectTimeout, socketTimeout) = retrieveTimeouts(requestData)
        var timeoutFails = 0

        connections.incrementAndGet()

        try {
            val resolver = config.dnsResolver
            val resolvedHost: String? = if (unixSocket == null && proxy == null && resolver != null) {
                val resolved = resolver(host)
                if (resolved.isEmpty()) throw FailToConnectException()
                resolved.first()
            } else {
                null
            }

            repeat(connectAttempts) {
                val address = when {
                    unixSocket != null -> UnixSocketAddress(unixSocket.path)
                    resolvedHost != null -> InetSocketAddress(resolvedHost, port)
                    else -> InetSocketAddress(host, port)
                }

                acquirePermits(address, requestData)
                val socket = connectWithTimeout(address, connectTimeout, socketTimeout) ?: run {
                    timeoutFails++
                    return@repeat
                }

                try {
                    val connection = socket.connection()
                    if (!secure) return@connect address to connection

                    if (proxy?.type == ProxyType.HTTP) {
                        startTunnel(requestData, connection.output, connection.input)
                    }

                    if (unixSocket != null) {
                        throw IllegalArgumentException("TLS over Unix sockets is not supported")
                    }

                    val realAddress = when (proxy) {
                        null ->
                            address as? InetSocketAddress
                                ?: throw IllegalArgumentException("Expected InetSocketAddress for TLS connection")

                        else -> InetSocketAddress(requestData.url.host, requestData.url.port)
                    }
                    // realAddress.hostname is an IP literal when dnsResolver was applied; preserve SNI.
                    val sniHostname = if (resolvedHost != null) host else realAddress.hostname
                    val tlsSocket = connection.tls(coroutineContext) {
                        takeFrom(config.https)
                        serverName = serverName ?: sniHostname
                    }
                    return address to tlsSocket.connection()
                } catch (cause: Throwable) {
                    closeAndRelease(socket, address)
                    throw cause
                }
            }
        } catch (cause: Throwable) {
            connections.decrementAndGet()
            throw cause
        }

        connections.decrementAndGet()

        throw getTimeoutException(connectAttempts, timeoutFails, requestData)
    }

    /**
     * Defines the exact type of exception based on [connectAttempts] and [timeoutFails].
     */
    private fun getTimeoutException(
        connectAttempts: Int,
        timeoutFails: Int,
        request: HttpRequestData
    ): Exception = when (timeoutFails) {
        connectAttempts -> ConnectTimeoutException(request)
        else -> FailToConnectException()
    }

    /**
     * Takes timeout attributes from [config] and [HttpTimeout.HttpTimeoutCapabilityConfiguration] and returns a pair of
     * connection timeout and socket timeout to be applied.
     */
    private fun retrieveTimeouts(requestData: HttpRequestData): Pair<Long, Long> {
        val default = config.endpoint.connectTimeout to config.endpoint.socketTimeout
        val timeoutAttributes = requestData.getCapabilityOrNull(HttpTimeoutCapability)
            ?: return default

        val socketTimeout = timeoutAttributes.socketTimeoutMillis ?: config.endpoint.socketTimeout
        val connectTimeout = timeoutAttributes.connectTimeoutMillis ?: config.endpoint.connectTimeout
        return connectTimeout to socketTimeout
    }

    /**
     * Waits for the connection permits for [address] no longer than [EndpointConfig.connectionRequestTimeout]
     * and the engine's request timeout, which otherwise starts only after connecting.
     */
    private suspend fun acquirePermits(address: SocketAddress, requestData: HttpRequestData) {
        val requestTimeout = getRequestTimeout(requestData, config).zeroToInfinite()
        val connectionRequestTimeout = config.endpoint.connectionRequestTimeout.zeroToInfinite()
        // The timeout may expire right after the permits are acquired, so its result alone can't be trusted
        var acquired = false
        try {
            withTimeoutOrNull(minOf(requestTimeout, connectionRequestTimeout)) {
                connectionFactory.acquire(address)
                acquired = true
            }
        } catch (cause: Throwable) {
            if (acquired) connectionFactory.release(address)
            throw cause
        }
        if (acquired) return

        val url = requestData.url.toString()
        if (requestTimeout <= connectionRequestTimeout) throw HttpRequestTimeoutException(url, requestTimeout)
        throw ConnectTimeoutException(
            "Connection request timeout has expired: the limit of open connections is reached " +
                "[url=$url, connection_request_timeout=$connectionRequestTimeout ms]"
        )
    }

    private fun Long.zeroToInfinite(): Long = if (this == 0L) HttpTimeoutConfig.INFINITE_TIMEOUT_MS else this

    /**
     * Connects to [address], or returns `null` when [connectTimeout] expires first.
     * The connection permits must be already acquired; they are released if no socket is returned.
     *
     * The socket is assigned inside the timeout block rather than returned from it: `withTimeout` drops the
     * block's result when it is cancelled right as the connect completes, and the connected socket would leak
     * together with its connection permits. A socket that connected but can't be handed back is closed and
     * released.
     */
    private suspend fun connectWithTimeout(
        address: SocketAddress,
        connectTimeout: Long,
        socketTimeout: Long,
    ): Socket? {
        var socket: Socket? = null
        val open: suspend () -> Socket = {
            connectionFactory.connect(address) {
                this.socketTimeout = socketTimeout
            }
        }

        try {
            when (connectTimeout) {
                HttpTimeoutConfig.INFINITE_TIMEOUT_MS -> socket = open()
                else -> withTimeout(connectTimeout) { socket = open() }
            }
            return socket
        } catch (cause: Throwable) {
            closeAndRelease(socket, address)
            // An enclosing scope's timeout arrives as the same exception type; only swallow this one's.
            if (cause is TimeoutCancellationException && currentCoroutineContext().isActive) return null
            throw cause
        }
    }

    private fun closeAndRelease(socket: Socket?, address: SocketAddress) {
        try {
            socket?.close()
        } catch (cause: Throwable) {
            LOGGER.debug("An error occurred while closing socket", cause)
        }

        connectionFactory.release(address)
    }

    private fun releaseConnection(address: SocketAddress) {
        connectionFactory.release(address)
        connections.decrementAndGet()
    }

    override fun close() {
        timeout.cancel()
    }

    companion object {
        const val CONTINUE_RESPONSE_TIMEOUT_MILLIS = 1000L
    }
}

@OptIn(DelicateCoroutinesApi::class)
private fun setupTimeout(callContext: CoroutineContext, request: HttpRequestData, timeout: Long) {
    if (timeout == HttpTimeoutConfig.INFINITE_TIMEOUT_MS || timeout == 0L) return

    val timeoutJob = GlobalScope.launch(CoroutineName("cio-request-timeout")) {
        delay(timeout)
        callContext.job.cancel("Request is timed out", HttpRequestTimeoutException(request))
    }

    callContext.job.invokeOnCompletion {
        timeoutJob.cancel()
    }
}

public class FailToConnectException : Exception("Connect timed out or retry attempts exceeded")

internal expect fun Throwable.mapToKtor(request: HttpRequestData): Throwable

@OptIn(InternalAPI::class)
internal fun getRequestTimeout(
    request: HttpRequestData,
    engineConfig: CIOEngineConfig
): Long {
    /**
     * The request timeout is handled by the plugin and disabled for the WebSockets and SSE.
     */
    val isWebSocket = request.url.protocol.isWebsocket()
    if (request.getCapabilityOrNull(HttpTimeoutCapability) != null ||
        isWebSocket ||
        request.isUpgradeRequest() ||
        request.isSseRequest()
    ) {
        return HttpTimeoutConfig.INFINITE_TIMEOUT_MS
    }

    return engineConfig.requestTimeout
}
