/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.routing

import io.ktor.events.EventDefinition
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.util.*
import io.ktor.util.logging.*
import io.ktor.util.pipeline.*
import io.ktor.utils.io.*

@InternalAPI
public val RoutingFailureStatusCode: AttributeKey<HttpStatusCode> = AttributeKey("RoutingFailureStatusCode")

internal val LOGGER = KtorSimpleLogger("io.ktor.server.routing.Routing")

/**
 * A root routing node of an [Application].
 * You can learn more about routing in Ktor from [Routing](https://ktor.io/docs/routing-in-ktor.html).
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.routing.RoutingRoot)
 *
 * @param application is an instance of [Application] for this routing node.
 */
@KtorDsl
public class RoutingRoot(
    public val application: Application
) : RoutingNode(
    parent = null,
    selector = RootRouteSelector(application.rootPath),
    application.developmentMode,
    application.environment
),
    Routing {
    private val tracers = mutableListOf<(RoutingResolveTrace) -> Unit>()

    /**
     * Lazy, cached path-only fast-path index over this routing tree.
     *
     * The tree is built on first access using a snapshot of the current tree and reused for
     * the lifetime of this [RoutingRoot]. It is intentionally not invalidated on dynamic
     * route additions in this revision; routes that are added after the first request will
     * still resolve correctly via the DFS fallback, but will not benefit from fast-path
     * resolution until the cache is rebuilt.
     */
    internal val pathTree: RoutingPathTree by lazy { RoutingPathTree.build(this) }

    init {
        addDefaultTracing()
    }

    private fun addDefaultTracing() {
        // Only add the tracer if trace logging is enabled to avoid allocating
        // RoutingResolveTrace and RoutingResolveTraceEntry objects on every request
        if (LOGGER.isTraceEnabled) {
            tracers.add {
                LOGGER.trace { it.buildText() }
            }
        }
    }

    /**
     * Registers a function used to trace route resolution.
     * Might be useful if you need to understand why a route isn't executed.
     * To learn more, see [Tracing routes](https://ktor.io/docs/tracing-routes.html).
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.routing.RoutingRoot.trace)
     */
    public override fun trace(block: (RoutingResolveTrace) -> Unit) {
        tracers.add(block)
    }

    @OptIn(InternalAPI::class)
    public suspend fun interceptor(context: PipelineContext<Unit, PipelineCall>) {
        val call = context.call
        var explicitHeadFailure: HttpStatusCode? = null

        // A HEAD request may be handled as GET (for example, by AutoHeadResponse).
        // In this case, an explicit HEAD route takes precedence over the GET one.
        if (call.request.isHeadHandledAsGet()) {
            when (val headResult = resolveAsHead(call)) {
                is RoutingResolveResult.Success -> if (headResult.route.hasHeadMethodSelector()) {
                    executeResult(context, headResult.route, headResult.parameters)
                    return
                }

                is RoutingResolveResult.Failure -> {
                    // Keep a failure produced by a matched HEAD route (e.g., a missing parameter)
                    // in case the call cannot be resolved as GET either.
                    explicitHeadFailure = headResult.errorStatusCode.takeUnless {
                        it == HttpStatusCode.NotFound || it == HttpStatusCode.MethodNotAllowed
                    }
                }
            }
        }

        // Fast path, if we can resolve the route entirely from the path and there are no tracers
        if (tracers.isEmpty()) {
            val fast = tryResolveFast(call, call.request.httpMethod)
            if (fast != null) {
                executeResult(context, fast.route, fast.parameters)
                return
            }
        }

        val resolveContext = RoutingResolveContext(this, call, tracers)
        when (val resolveResult = resolveContext.resolve()) {
            is RoutingResolveResult.Success ->
                executeResult(context, resolveResult.route, resolveResult.parameters)

            is RoutingResolveResult.Failure ->
                call.attributes.put(RoutingFailureStatusCode, explicitHeadFailure ?: resolveResult.errorStatusCode)
        }
    }

    private fun tryResolveFast(call: PipelineCall, method: HttpMethod): RoutingResolveResult.Success? = try {
        pathTree.tryResolve(call.request.path(), method)
    } catch (cause: URLDecodeException) {
        throw BadRequestException("Url decode failed for ${call.request.uri}", cause)
    }

    private suspend fun resolveAsHead(call: PipelineCall): RoutingResolveResult {
        if (tracers.isEmpty()) {
            tryResolveFast(call, HttpMethod.Head)?.let { return it }
        }
        return RoutingResolveContext(this, call, tracers)
            .apply { methodOverride = HttpMethod.Head }
            .resolve()
    }

    private fun RoutingNode.hasHeadMethodSelector(): Boolean {
        var node: RoutingNode? = this
        while (node != null) {
            if ((node.selector as? HttpMethodRouteSelector)?.method == HttpMethod.Head) return true
            node = node.parent
        }
        return false
    }

    private suspend fun executeResult(
        context: PipelineContext<Unit, PipelineCall>,
        route: RoutingNode,
        parameters: Parameters
    ) {
        val routingCallPipeline = route.buildPipeline()
        val receivePipeline = merge(
            context.call.request.pipeline,
            routingCallPipeline.receivePipeline
        ) { ApplicationReceivePipeline(developmentMode) }

        val responsePipeline = merge(
            context.call.response.pipeline,
            routingCallPipeline.sendPipeline
        ) { ApplicationSendPipeline(developmentMode) }

        val routingApplicationCall = RoutingPipelineCall(
            context.call,
            route,
            context.coroutineContext,
            receivePipeline,
            responsePipeline,
            parameters
        )
        val routingCall = RoutingCall(routingApplicationCall)
        application.monitor.raise(RoutingCallStarted, routingCall)
        try {
            routingCallPipeline.execute(routingApplicationCall)
            if (!routingApplicationCall.isHandled) {
                routingApplicationCall.response.status()?.let { status ->
                    routingApplicationCall.respond(status)
                }
            }
        } catch (cause: Throwable) {
            routingCall.attributes.put(routingCallKey, routingCall)
            throw cause
        } finally {
            application.monitor.raise(RoutingCallFinished, routingCall)
        }
    }

    private inline fun <Subject : Any, Context : Any, P : Pipeline<Subject, Context>> merge(
        first: P,
        second: P,
        build: () -> P
    ): P {
        if (first.isEmpty) {
            return second
        }
        if (second.isEmpty) {
            return first
        }
        return build().apply {
            merge(first)
            merge(second)
        }
    }

    /**
     * An installation object of the [RoutingRoot] plugin.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.routing.RoutingRoot.Plugin)
     */
    public companion object Plugin : BaseApplicationPlugin<Application, Routing, RoutingRoot> {

        /**
         * A definition for an event that is fired when routing-based call processing starts.
         *
         * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.routing.RoutingRoot.Plugin.RoutingCallStarted)
         */
        public val RoutingCallStarted: EventDefinition<RoutingCall> = EventDefinition()

        /**
         * A definition for an event that is fired when routing-based call processing is finished.
         *
         * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.routing.RoutingRoot.Plugin.RoutingCallFinished)
         */
        public val RoutingCallFinished: EventDefinition<RoutingCall> = EventDefinition()

        override val key: AttributeKey<RoutingRoot> = AttributeKey("Routing")

        override fun install(pipeline: Application, configure: Routing.() -> Unit): RoutingRoot {
            val routingRoot = RoutingRoot(pipeline).apply(configure)
            pipeline.intercept(Call) { routingRoot.interceptor(this) }
            return routingRoot
        }
    }
}

/**
 * Gets an [Application] for this [RoutingNode] by scanning the hierarchy to the root.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.routing.application)
 */
public val Route.application: Application
    get() = when (this) {
        is RoutingRoot -> application

        else -> parent?.application ?: throw UnsupportedOperationException(
            "Cannot retrieve application from unattached routing entry"
        )
    }

/**
 * Installs a [RoutingRoot] plugin for this [Application] and runs a [configuration] script on it.
 * You can learn more about routing in Ktor from [Routing](https://ktor.io/docs/routing-in-ktor.html).
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.routing.routing)
 */
public fun Application.routing(configuration: Routing.() -> Unit): RoutingRoot =
    pluginOrNull(RoutingRoot)?.apply(configuration) ?: install(RoutingRoot, configuration)

internal val routingCallKey = AttributeKey<RoutingCall>("RoutingHandler")
