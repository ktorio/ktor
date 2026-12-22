/*
 * Copyright 2014-2025 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.engine

import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.server.application.*
import io.ktor.server.engine.internal.*
import io.ktor.server.http.*
import io.ktor.server.response.*
import io.ktor.util.*
import io.ktor.util.cio.*
import io.ktor.util.internal.*
import io.ktor.util.logging.Logger
import io.ktor.utils.io.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CopyableThrowable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private val ERROR_CONTENT = object : OutgoingContent.NoContent() {
    override val status: HttpStatusCode = HttpStatusCode.InternalServerError
}

private val EMPTY_CONTENT = object : OutgoingContent.NoContent() {}

// RFC 9110 §8.6
private val HttpStatusCode.forbidsContentLength: Boolean
    get() = value in 100..199 || this == HttpStatusCode.NoContent

// RFC 9110 §6.4.1, §15.3.6
private val HttpStatusCode.forbidsBody: Boolean
    get() = forbidsContentLength || this == HttpStatusCode.ResetContent || this == HttpStatusCode.NotModified

public abstract class BaseApplicationResponse(
    final override val call: PipelineCall
) : PipelineResponse {
    private var status: HttpStatusCode? = null

    override val isCommitted: Boolean
        get() = responded

    final override var isSent: Boolean = false
        @InternalAPI
        protected set

    private var responseCookies: ResponseCookies? = null

    override val cookies: ResponseCookies
        get() = responseCookies ?: ResponseCookies(this).also { responseCookies = it }

    override fun status(): HttpStatusCode? = status
    override fun status(value: HttpStatusCode) {
        status = value
        setStatus(value)
    }

    private var responded = false

    private var callPipeline: ApplicationSendPipeline? = null

    @Deprecated(
        "A call's own send pipeline will be removed. Intercept the application's or a route's instead, " +
            "for example with onCallRespond in a plugin, and use execute() to run it."
    )
    public final override val pipeline: ApplicationSendPipeline
        get() = callPipeline ?: ApplicationSendPipeline(call.application.developmentMode).apply {
            resetFrom(call.application.sendPipeline)
        }.also { callPipeline = it }

    override suspend fun execute(call: PipelineCall, subject: Any): Any = pipelineToRun.execute(call, subject)

    internal val pipelineToRun: ApplicationSendPipeline
        get() = callPipeline ?: call.application.sendPipeline

    /**
     * Commit header values and status and pass them to the underlying engine
     */
    protected fun commitHeaders(content: OutgoingContent) {
        if (responded) throw ResponseAlreadySentException()
        responded = true

        var transferEncodingSet = false

        content.status?.let { status(it) } ?: status() ?: status(HttpStatusCode.OK)
        val status = status() ?: HttpStatusCode.OK
        val dropContentLength = status.forbidsContentLength || status == HttpStatusCode.ResetContent

        content.headers.forEach { name, values ->
            if (dropContentLength && name.equals(HttpHeaders.ContentLength, ignoreCase = true)) {
                return@forEach
            }
            when (name) {
                HttpHeaders.TransferEncoding -> transferEncodingSet = true

                HttpHeaders.Upgrade -> {
                    if (content !is OutgoingContent.ProtocolUpgrade) {
                        throw InvalidHeaderForContent(HttpHeaders.Upgrade, "non-upgrading response")
                    }
                    for (value in values) {
                        headers.append(name, value, safeOnly = false)
                    }
                    return@forEach
                }
            }

            for (value in values) {
                headers.append(name, value)
            }
        }

        val contentLength = content.contentLength
        when {
            status.forbidsContentLength -> {}

            status == HttpStatusCode.ResetContent -> {
                headers.append(HttpHeaders.ContentLength, "0", safeOnly = false)
            }

            contentLength != null -> {
                // TODO: What should we do if TransferEncoding was set and length is present?
                headers.append(HttpHeaders.ContentLength, contentLength.toStringFast(), safeOnly = false)
            }

            // Unknown representation length, the body is never sent
            status == HttpStatusCode.NotModified -> {}

            !transferEncodingSet -> {
                when (content) {
                    is OutgoingContent.ProtocolUpgrade -> {
                    }

                    is OutgoingContent.NoContent -> {
                        // Unknown representation length, so HEAD responses shouldn't claim zero
                        if (call.request.local.method != HttpMethod.Head) {
                            headers.append(HttpHeaders.ContentLength, "0", safeOnly = false)
                        }
                    }

                    else -> headers.append(HttpHeaders.TransferEncoding, "chunked", safeOnly = false)
                }
            }
        }

        if (!headers.contains(HttpHeaders.ContentType)) {
            content.contentType?.let {
                headers.append(HttpHeaders.ContentType, it.toString(), safeOnly = false)
            }
        }

        val connection = call.request.headers[HttpHeaders.Connection]
        if (connection != null && !call.response.headers.contains(HttpHeaders.Connection)) {
            when {
                connection.equals("close", true) -> header("Connection", "close")
                connection.equals("keep-alive", true) -> header("Connection", "keep-alive")
            }
        }
    }

    /**
     * Process response outgoing [content]
     */
    protected open suspend fun respondOutgoingContent(content: OutgoingContent) {
        if (isBodyForbidden(content)) {
            respondWithoutBody(content)
            @OptIn(InternalAPI::class)
            isSent = true
            return
        }

        when (content) {
            is OutgoingContent.ProtocolUpgrade -> {
                commitHeaders(content)
                respondUpgrade(content)
            }

            // ByteArrayContent is most efficient
            is OutgoingContent.ByteArrayContent -> {
                // First call user code to acquire bytes, because it could fail
                val bytes = content.bytes()
                // If bytes are fine, commit headers and send data
                commitHeaders(content)
                respondFromBytes(bytes)
            }

            // WriteChannelContent is more efficient than ReadChannelContent
            is OutgoingContent.WriteChannelContent -> {
                // First set headers
                commitHeaders(content)
                // need to be in external function to keep tail suspend call
                respondWriteChannelContent(content)
            }

            // Pipe is the least efficient
            is OutgoingContent.ReadChannelContent -> {
                // First call user code to acquire read channel, because it could fail
                val readChannel = content.readFrom()
                try {
                    // If channel is fine, commit headers and pipe data
                    commitHeaders(content)
                    respondFromChannel(readChannel)
                } finally {
                    readChannel.cancel()
                }
            }

            // Do nothing, but maintain `when` exhaustiveness
            is OutgoingContent.NoContent -> {
                commitHeaders(content)
                respondNoContent(content)
            }

            is OutgoingContent.ContentWrapper -> respondOutgoingContent(content.delegate())
        }
        @OptIn(InternalAPI::class)
        isSent = true
    }

    private fun isBodyForbidden(content: OutgoingContent): Boolean {
        if (content is OutgoingContent.ProtocolUpgrade || content is OutgoingContent.ContentWrapper) return false
        val status = content.status ?: status() ?: HttpStatusCode.OK
        return status.forbidsBody
    }

    private suspend fun respondWithoutBody(content: OutgoingContent) {
        // Don't produce a body that must not be sent, but release an already opened one
        if (content is OutgoingContent.ReadChannelContent) content.readFrom().cancel()
        commitHeaders(content)
        respondNoContent(content as? OutgoingContent.NoContent ?: EMPTY_CONTENT)
    }

    /**
     * Process response with no content
     */
    protected open suspend fun respondNoContent(content: OutgoingContent.NoContent) {
        // Do nothing by default
    }

    /**
     * Process response [content] using [OutgoingContent.WriteChannelContent.writeTo].
     */
    protected open suspend fun respondWriteChannelContent(content: OutgoingContent.WriteChannelContent) {
        // Retrieve response channel, that might send out headers, so it should go after commitHeaders
        responseChannel().use {
            // Call user code to send data
//            val before = totalBytesWritten
            try {
                withContext(Dispatchers.IOBridge) {
                    content.writeTo(this@use)
                }
            } catch (closed: ClosedWriteChannelException) {
                throw ChannelWriteException(exception = closed)
            }

            // TODO currently we can't ensure length like that
            // because a joined channel doesn't increment totalBytesWritten
//            headers[HttpHeaders.ContentLength]?.toLong()?.let { length ->
//                val written = totalBytesWritten - before
//                ensureLength(length, written)
//            }
        }
    }

    /**
     * Respond with [bytes] content
     */
    protected open suspend fun respondFromBytes(bytes: ByteArray) {
        headers[HttpHeaders.ContentLength]?.toLong()?.let { length ->
            ensureLength(length, bytes.size.toLong())
        }

        withContext(Dispatchers.Unconfined) {
            responseChannel().use {
                writeFully(bytes)
            }
        }
    }

    /**
     * Respond from [readChannel]
     */
    protected open suspend fun respondFromChannel(readChannel: ByteReadChannel) {
        responseChannel().use {
            val length = headers[HttpHeaders.ContentLength]?.toLong()
            val copied = withContext(Dispatchers.Unconfined) {
                readChannel.copyTo(this@use, length ?: Long.MAX_VALUE)
            }

            length ?: return@use
            val discarded = readChannel.discard(max = 1)
            ensureLength(length, copied + discarded)
        }
    }

    private fun ensureLength(expected: Long, actual: Long) {
        if (expected < actual) throw BodyLengthIsTooLong(expected)
        if (expected > actual) throw BodyLengthIsTooSmall(expected, actual)
    }

    /**
     * Process upgrade response
     */
    protected abstract suspend fun respondUpgrade(upgrade: OutgoingContent.ProtocolUpgrade)

    /**
     * Get response output channel
     */
    protected abstract suspend fun responseChannel(): ByteWriteChannel

    /**
     * Set underlying engine's response status
     */
    protected abstract fun setStatus(statusCode: HttpStatusCode)

    @UseHttp2Push
    override fun push(builder: ResponsePushBuilder) {
        link(builder.url.buildString(), LinkHeader.Rel.Prefetch)
    }

    /**
     * Thrown when there was already response sent but we are trying to respond again
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.engine.BaseApplicationResponse.ResponseAlreadySentException)
     */
    public class ResponseAlreadySentException : IllegalStateException("Response has already been sent")

    /**
     * [OutgoingContent] is trying to set some header that is not allowed for this content type.
     * For example, only upgrade content can set `Upgrade` header.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.engine.BaseApplicationResponse.InvalidHeaderForContent)
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    public class InvalidHeaderForContent(
        private val name: String,
        private val content: String
    ) : IllegalStateException("Header $name is not allowed for $content"),
        CopyableThrowable<InvalidHeaderForContent> {
        override fun createCopy(): InvalidHeaderForContent = InvalidHeaderForContent(name, content).also {
            it.initCauseBridge(this)
        }
    }

    /**
     * Content's body size doesn't match the provided one in `Content-Length` header
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.engine.BaseApplicationResponse.BodyLengthIsTooSmall)
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    public class BodyLengthIsTooSmall(
        private val expected: Long,
        private val actual: Long
    ) : IllegalStateException("Body.size is too small. Body: $actual, Content-Length: $expected"),
        CopyableThrowable<BodyLengthIsTooSmall> {
        override fun createCopy(): BodyLengthIsTooSmall = BodyLengthIsTooSmall(expected, actual).also {
            it.initCauseBridge(this)
        }
    }

    /**
     * Content's body size doesn't match the provided one in `Content-Length` header
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.engine.BaseApplicationResponse.BodyLengthIsTooLong)
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    public class BodyLengthIsTooLong(
        private val expected: Long
    ) : IllegalStateException("Body.size is too long. Expected $expected"), CopyableThrowable<BodyLengthIsTooLong> {
        override fun createCopy(): BodyLengthIsTooLong = BodyLengthIsTooLong(expected).also {
            it.initCauseBridge(this)
        }
    }

    public companion object {
        /**
         * Attribute key to access engine's response instance.
         * This is engine internal API and should be never used by end-users
         * unless you are writing your own engine implementation
         *
         * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.engine.BaseApplicationResponse.Companion.EngineResponseAttributeKey)
         */
        public val EngineResponseAttributeKey: AttributeKey<BaseApplicationResponse> =
            AttributeKey("EngineResponse")

        /**
         * Install an application-wide send pipeline interceptor into [ApplicationSendPipeline.Engine] phase
         * to start response object processing via [respondOutgoingContent]
         *
         * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.engine.BaseApplicationResponse.Companion.setupSendPipeline)
         */
        public fun setupSendPipeline(sendPipeline: ApplicationSendPipeline) {
            sendPipeline.intercept(ApplicationSendPipeline.Engine) { body ->
                if (call.isHandled) return@intercept

                if (body !is OutgoingContent) {
                    throw IllegalArgumentException(
                        "Response pipeline couldn't transform '${body::class}' to the OutgoingContent"
                    )
                }

                val response = call.response as? BaseApplicationResponse
                    ?: call.attributes[EngineResponseAttributeKey]

                response.respondOutgoingContent(body)
            }
        }

        internal fun setupFallbackResponse(application: EnginePipeline, logger: Logger) {
            val inDevMode = application.developmentMode
            application.intercept(EnginePipeline.Before) {
                try {
                    proceed()
                } catch (cause: Throwable) {
                    currentCoroutineContext().ensureActive()
                    if (cause is CancellationException) throw cause
                    if (call.isHandled) return@intercept

                    logger.error("Unhandled server error: \"${cause.message}\"", cause)

                    val response = call.response as? BaseApplicationResponse
                        ?: call.attributes[EngineResponseAttributeKey]

                    val message = cause.message
                    val content = when {
                        inDevMode -> ExceptionPageContent(call, cause)

                        message != null -> TextContent(
                            text = message,
                            contentType = ContentType.Text.Plain,
                            status = HttpStatusCode.InternalServerError
                        )

                        else -> ERROR_CONTENT
                    }

                    response.respondOutgoingContent(content)
                }
            }
        }
    }
}
