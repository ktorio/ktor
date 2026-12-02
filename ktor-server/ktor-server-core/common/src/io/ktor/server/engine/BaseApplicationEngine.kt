/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.engine

import io.ktor.events.*
import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.server.application.*
import io.ktor.server.http.content.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.util.date.*
import io.ktor.util.pipeline.*
import io.ktor.utils.io.*
import kotlinx.coroutines.CompletableDeferred

/**
 * Base class for implementing [ApplicationEngine]
 *
 * It creates default engine pipeline, provides [application] property and installs default transformations
 * on respond and receive
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.engine.BaseApplicationEngine)
 *
 * @param environment instance of [ApplicationEnvironment] for this engine
 * @param pipeline pipeline to use with this engine
 */
public abstract class BaseApplicationEngine(
    public final override val environment: ApplicationEnvironment,
    protected val monitor: Events,
    developmentMode: Boolean,
    public val pipeline: EnginePipeline = defaultEnginePipeline(environment.config, developmentMode)
) : ApplicationEngine {

    /**
     * Configuration for the [BaseApplicationEngine].
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.engine.BaseApplicationEngine.Configuration)
     */
    public open class Configuration : ApplicationEngine.Configuration()

    protected val resolvedConnectorsDeferred: CompletableDeferred<List<EngineConnectorConfig>> = CompletableDeferred()

    init {
        val environment = environment
        val info = StartupInfo()
        val pipeline = pipeline

        BaseApplicationResponse.setupSendPipeline(pipeline.sendPipeline)
        BaseApplicationResponse.setupFallbackResponse(pipeline, environment.log)

        monitor.subscribe(ApplicationStarting) {
            if (!info.isFirstLoading) {
                info.initializedStartAt = getTimeMillis()
            }
            it.receivePipeline.merge(pipeline.receivePipeline)
            it.sendPipeline.merge(pipeline.sendPipeline)
            it.receivePipeline.installDefaultTransformations()
            it.sendPipeline.installDefaultTransformations()
            it.installDefaultInterceptors()
            it.installDefaultTransformationChecker()
        }

        monitor.subscribe(ApplicationStarted) {
            val finishedAt = getTimeMillis()
            val elapsedTimeInSeconds = (finishedAt - info.initializedStartAt) / 1_000.0
            if (info.isFirstLoading) {
                environment.log.info("Application started in $elapsedTimeInSeconds seconds.")
                info.isFirstLoading = false
            } else {
                environment.log.info("Application auto-reloaded in $elapsedTimeInSeconds seconds.")
            }
        }
    }

    override suspend fun resolvedConnectors(): List<EngineConnectorConfig> {
        return resolvedConnectorsDeferred.await()
    }
}

private const val STRICT_HOST_HEADER_PROPERTY = "ktor.deployment.strictHostHeader"
private const val HTTP_1_1 = "HTTP/1.1"

private val HOST_HEADER_FORBIDDEN_CHARACTERS = setOf('/', '?', '#', '@', ',')

private suspend fun PipelineContext<Unit, PipelineCall>.verifyHostHeader(strict: Boolean) {
    val hostHeaders = call.request.headers.getAll(HttpHeaders.Host)

    if (hostHeaders != null && hostHeaders.size > 1) {
        rejectBadRequest()
        return
    }

    if (!strict) return

    val host = hostHeaders?.singleOrNull()

    if (host == null) {
        if (call.request.httpVersion == HTTP_1_1) {
            rejectBadRequest()
        }
        return
    }

    if (!isValidHostHeader(host)) {
        rejectBadRequest()
    }
}

private suspend fun PipelineContext<Unit, PipelineCall>.rejectBadRequest() {
    call.respond(HttpStatusCode.BadRequest)
    finish()
}

// Engines validate the Host header with different strictness, so keep the check here
// to guarantee the same behaviour for every engine.
private fun isValidHostHeader(value: String): Boolean {
    if (value.isEmpty()) return false

    val hasInvalidCharacter = value.any {
        it in HOST_HEADER_FORBIDDEN_CHARACTERS || it.isWhitespace() || it.code < 0x20 || it.code == 0x7f
    }
    if (hasInvalidCharacter) return false

    if (value.startsWith("[")) {
        val closingBracket = value.indexOf(']')
        if (closingBracket <= 1) return false

        val literal = value.substring(0, closingBracket + 1)
        if (!hostIsIp(literal)) return false

        val remainder = value.substring(closingBracket + 1)
        return remainder.isEmpty() || (remainder.startsWith(':') && remainder.substring(1).isValidPort())
    }

    val colonIndex = value.indexOf(':')
    if (colonIndex != value.lastIndexOf(':')) return false
    if (colonIndex == 0) return false
    if (colonIndex == -1) return true

    val host = value.substring(0, colonIndex)
    return host.isNotEmpty() && value.substring(colonIndex + 1).isValidPort()
}

private fun String.isValidPort(): Boolean =
    isNotEmpty() && all { it in '0'..'9' } && toIntOrNull()?.let { it in 1..65535 } == true

private class StartupInfo {
    var isFirstLoading = true
    var initializedStartAt = getTimeMillis()
}

@OptIn(InternalAPI::class)
private fun Application.installDefaultInterceptors() {
    intercept(ApplicationCallPipeline.Fallback) {
        if (call.isHandled) return@intercept

        val status = call.response.status()
            ?: call.attributes.getOrNull(RoutingFailureStatusCode)
            ?: HttpStatusCode.NotFound

        call.respond(status)
    }

    val strictHostHeader = environment.config
        .propertyOrNull(STRICT_HOST_HEADER_PROPERTY)
        ?.getString()
        ?.toBooleanStrictOrNull()
        ?: true

    intercept(ApplicationCallPipeline.Call) {
        verifyHostHeader(strictHostHeader)
    }
}

private fun Application.installDefaultTransformationChecker() {
    val checkBodyPhase = PipelinePhase("BodyTransformationCheckPostRender")
    sendPipeline.insertPhaseAfter(ApplicationSendPipeline.Render, checkBodyPhase)
    sendPipeline.intercept(checkBodyPhase) { subject ->
        if (subject !is OutgoingContent) {
            proceedWith(HttpStatusCodeContent(HttpStatusCode.NotAcceptable))
        }
    }
}
