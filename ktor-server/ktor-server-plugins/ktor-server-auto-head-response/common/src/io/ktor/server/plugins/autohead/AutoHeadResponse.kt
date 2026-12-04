/*
 * Copyright 2014-2022 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.plugins.autohead

import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.server.application.*
import io.ktor.server.application.hooks.*
import io.ktor.server.plugins.*
import io.ktor.server.routing.*
import io.ktor.util.*
import io.ktor.util.pipeline.*

/**
 * A plugin that provides the ability to automatically respond to a `HEAD` request for every route that has a `GET` defined.
 * You can use `AutoHeadResponse` to avoid creating a separate `head` handler if you need to somehow process a response
 * on the client before getting the actual content.
 * If a request resolves to an explicitly defined `HEAD` route, that route handles the request instead.
 * You can learn more from [AutoHeadResponse](https://ktor.io/docs/autoheadresponse.html).
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.autohead.AutoHeadResponse)
 */
public val AutoHeadResponse: ApplicationPlugin<Unit> = createApplicationPlugin("AutoHeadResponse") {
    // Routes are expected to be defined before the first request, like for the routing fast path
    val hasExplicitHeadRoutes by lazy {
        application.pluginOrNull(RoutingRoot)?.hasExplicitHeadRoute() == true
    }

    onCall { call ->
        if (call.request.local.method != HttpMethod.Head) return@onCall
        if (call.request.origin.method == HttpMethod.Head) call.attributes.put(HandledAsGetKey, Unit)
        call.mutableOriginConnectionPoint.method = HttpMethod.Get
    }

    // Runs after all plugins have prepared the call, so the routing state matches the one used by routing itself
    on(BeforeRouting) { call ->
        if (!call.attributes.contains(HandledAsGetKey) || !hasExplicitHeadRoutes) return@on
        // Another plugin may have changed the method after the rewrite
        if (call.request.origin.method != HttpMethod.Get) return@on
        call.mutableOriginConnectionPoint.method = HttpMethod.Head
        if (!call.resolvesToExplicitHeadRoute()) {
            call.mutableOriginConnectionPoint.method = HttpMethod.Get
        }
    }

    on(ResponseBodyReadyForSend) { call, content ->
        if (call.request.local.method != HttpMethod.Head) return@on
        if (content is OutgoingContent.NoContent) return@on
        if (content is OutgoingContent.ReadChannelContent) content.readFrom().cancel(null)
        transformBodyTo(HeadResponse(content))
    }
}

private val HandledAsGetKey = AttributeKey<Unit>("AutoHeadResponseHandledAsGet")

private object BeforeRouting : Hook<suspend (PipelineCall) -> Unit> {
    private val phase = PipelinePhase("AutoHeadResponse")

    override fun install(pipeline: ApplicationCallPipeline, handler: suspend (PipelineCall) -> Unit) {
        pipeline.insertPhaseAfter(ApplicationCallPipeline.Plugins, phase)
        pipeline.intercept(phase) { handler(call) }
    }
}

private fun RoutingNode.hasExplicitHeadRoute(): Boolean =
    (selector as? HttpMethodRouteSelector)?.method == HttpMethod.Head || children.any { it.hasExplicitHeadRoute() }

private suspend fun PipelineCall.resolvesToExplicitHeadRoute(): Boolean {
    val routing = application.pluginOrNull(RoutingRoot) ?: return false
    val result = RoutingResolveContext(routing, this, emptyList()).resolve()
    if (result !is RoutingResolveResult.Success) return false

    var node: RoutingNode? = result.route
    while (node != null) {
        if ((node.selector as? HttpMethodRouteSelector)?.method == HttpMethod.Head) return true
        node = node.parent
    }
    return false
}

private class HeadResponse(val original: OutgoingContent) : OutgoingContent.NoContent() {
    override val status: HttpStatusCode? get() = original.status
    override val contentType: ContentType? get() = original.contentType
    override val contentLength: Long? get() = original.contentLength
    override fun <T : Any> getProperty(key: AttributeKey<T>) = original.getProperty(key)
    override fun <T : Any> setProperty(key: AttributeKey<T>, value: T?) = original.setProperty(key, value)
    override val headers get() = original.headers
}
