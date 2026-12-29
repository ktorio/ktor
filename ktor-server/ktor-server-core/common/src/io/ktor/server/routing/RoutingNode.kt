/*
 * Copyright 2014-2025 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.routing

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.util.*
import io.ktor.util.collections.*
import io.ktor.util.pipeline.*
import io.ktor.util.reflect.*
import io.ktor.utils.io.*
import kotlin.coroutines.CoroutineContext

/**
 * Describes a node in a routing tree.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.routing.RoutingNode)
 *
 * @see [Application.routing]
 *
 * @param parent is a parent node in the tree, or null for root node.
 * @param selector is an instance of [RouteSelector] for this node.
 * @param developmentMode is flag to switch report level for stack traces.
 */

@KtorDsl
public open class RoutingNode(
    public override val parent: RoutingNode?,
    public override val selector: RouteSelector,
    developmentMode: Boolean = false,
    environment: ApplicationEnvironment
) : ApplicationCallPipeline(developmentMode, environment), Route {

    /**
     * List of child routes for this node.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.routing.RoutingNode.children)
     */
    public override val children: List<RoutingNode> get() = childList

    private val childList: MutableList<RoutingNode> = mutableListOf()

    private var cachedPipeline: ApplicationCallPipeline? = null
    private var cachedMergedPipelines: CachedMergedPipelines? = null

    internal val handlers = mutableListOf<RoutingHandler>()

    /**
     * Creates a child node in this node with a given [selector] or returns an existing one with the same selector.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.routing.RoutingNode.createChild)
     */
    public override fun createChild(selector: RouteSelector): RoutingNode {
        val existingEntry = childList.firstOrNull { it.selector == selector }
        if (existingEntry == null) {
            val entry = RoutingNode(this, selector, developmentMode, environment)
            childList.add(entry)
            return entry
        }
        return existingEntry
    }

    /**
     * Allows using a route instance for building additional routes.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.routing.RoutingNode.invoke)
     */
    public operator fun invoke(body: RoutingNode.() -> Unit): Unit = body()

    /**
     * Installs a handler into this route which is called when the route is selected for a call.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.routing.RoutingNode.handle)
     */
    public override fun handle(body: RoutingHandler) {
        handlers.add(body)

        // Adding a handler invalidates only pipeline for this entry
        cachedPipeline = null
        cachedMergedPipelines = null
    }

    override fun <F : Any> plugin(plugin: Plugin<*, *, F>): F = (this as ApplicationCallPipeline).plugin(plugin)

    override fun <B : Any, F : Any> install(
        plugin: Plugin<ApplicationCallPipeline, B, F>,
        configure: B.() -> Unit
    ): F = (this as ApplicationCallPipeline).install(plugin, configure)

    override fun afterIntercepted() {
        // Adding an interceptor invalidates pipelines for all children
        // We don't need synchronisation here, because order of intercepting and acquiring pipeline is indeterminate
        // If some child already cached its pipeline, it's ok to execute with outdated pipeline
        invalidateCachesRecursively()
    }

    private fun invalidateCachesRecursively() {
        cachedPipeline = null
        cachedMergedPipelines = null
        childList.forEach { it.invalidateCachesRecursively() }
    }

    internal fun buildMergedPipelines(
        applicationReceivePipeline: ApplicationReceivePipeline,
        applicationSendPipeline: ApplicationSendPipeline,
        routingPipeline: ApplicationCallPipeline
    ): MergedRoutingPipelines {
        val applicationReceivePipelineVersion = applicationReceivePipeline.interceptorsVersion
        val applicationSendPipelineVersion = applicationSendPipeline.interceptorsVersion

        cachedMergedPipelines?.let { cached ->
            if (cached.applicationReceivePipeline === applicationReceivePipeline &&
                cached.applicationReceivePipelineVersion == applicationReceivePipelineVersion &&
                cached.applicationSendPipeline === applicationSendPipeline &&
                cached.applicationSendPipelineVersion == applicationSendPipelineVersion &&
                cached.routingPipeline === routingPipeline
            ) {
                return cached.pipelines
            }
        }

        val receivePipeline = when {
            applicationReceivePipeline.isEmpty -> routingPipeline.receivePipeline

            routingPipeline.receivePipeline.isEmpty -> applicationReceivePipeline

            else -> ApplicationReceivePipeline(developmentMode).apply {
                merge(applicationReceivePipeline)
                merge(routingPipeline.receivePipeline)
            }
        }
        val sendPipeline = when {
            applicationSendPipeline.isEmpty -> routingPipeline.sendPipeline

            routingPipeline.sendPipeline.isEmpty -> applicationSendPipeline

            else -> ApplicationSendPipeline(developmentMode).apply {
                merge(applicationSendPipeline)
                merge(routingPipeline.sendPipeline)
            }
        }
        val pipelines = MergedRoutingPipelines(receivePipeline, sendPipeline)
        cachedMergedPipelines = CachedMergedPipelines(
            applicationReceivePipeline,
            applicationReceivePipelineVersion,
            applicationSendPipeline,
            applicationSendPipelineVersion,
            routingPipeline,
            pipelines
        )
        return pipelines
    }

    internal fun buildPipeline(): ApplicationCallPipeline = cachedPipeline ?: run {
        var current: RoutingNode? = this
        val pipeline = ApplicationCallPipeline(developmentMode, application.environment)
        val routePipelines = mutableListOf<ApplicationCallPipeline>()
        while (current != null) {
            routePipelines.add(current)
            current = current.parent
        }

        for (index in routePipelines.lastIndex downTo 0) {
            val routePipeline = routePipelines[index]
            pipeline.merge(routePipeline)
            pipeline.receivePipeline.merge(routePipeline.receivePipeline)
            pipeline.sendPipeline.merge(routePipeline.sendPipeline)
        }

        val handlers = handlers
        for (index in 0..handlers.lastIndex) {
            pipeline.intercept(Call) {
                val call = call as RoutingPipelineCall
                val routingContext = RoutingContext(call.routingCall)
                if (call.isHandled) return@intercept
                handlers[index].invoke(routingContext)
            }
        }
        cachedPipeline = pipeline
        pipeline
    }

    public fun hasHandler(): Boolean =
        handlers.isNotEmpty()

    override fun toString(): String {
        return when (val parentRoute = parent?.toString()) {
            null -> when (selector) {
                is TrailingSlashRouteSelector -> "/"
                else -> "/$selector"
            }

            else -> when (selector) {
                is TrailingSlashRouteSelector -> if (parentRoute.endsWith('/')) parentRoute else "$parentRoute/"
                else -> if (parentRoute.endsWith('/')) "$parentRoute$selector" else "$parentRoute/$selector"
            }
        }
    }
}

internal class MergedRoutingPipelines(
    val receivePipeline: ApplicationReceivePipeline,
    val sendPipeline: ApplicationSendPipeline
)

private class CachedMergedPipelines(
    val applicationReceivePipeline: ApplicationReceivePipeline,
    val applicationReceivePipelineVersion: Int,
    val applicationSendPipeline: ApplicationSendPipeline,
    val applicationSendPipelineVersion: Int,
    val routingPipeline: ApplicationCallPipeline,
    val pipelines: MergedRoutingPipelines
)

/**
 * A client's request that can be handled in [RoutingRoot].
 * To learn how to handle incoming requests, see [Handling requests](https://ktor.io/docs/requests.html).
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.routing.RoutingRequest)
 *
 * @see [RoutingCall]
 * @see [RoutingResponse]
 */
public class RoutingRequest internal constructor(
    public val pathVariables: Parameters,
    internal val request: PipelineRequest,
    public override val call: RoutingCall
) : ApplicationRequest {

    public override val queryParameters: Parameters get() = request.queryParameters
    public override val rawQueryParameters: Parameters get() = request.rawQueryParameters
    public override val headers: Headers get() = request.headers
    public override val local: RequestConnectionPoint get() = request.local
    public override val cookies: RequestCookies get() = request.cookies

    override fun receiveChannel(): ByteReadChannel = request.receiveChannel()
}

/**
 * A server's response that can be used to respond in [RoutingRoot].
 * To learn how to send responses inside route handlers, see [Sending responses](https://ktor.io/docs/responses.html).
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.routing.RoutingResponse)
 *
 * @see [RoutingCall]
 * @see [RoutingRequest]
 */
public class RoutingResponse internal constructor(
    public override val call: RoutingCall,
    internal val applicationResponse: PipelineResponse
) : ApplicationResponse {

    override val isCommitted: Boolean
        get() = applicationResponse.isCommitted

    override val isSent: Boolean
        get() = applicationResponse.isSent

    public override val headers: ResponseHeaders get() = applicationResponse.headers

    public override val cookies: ResponseCookies get() = applicationResponse.cookies

    override fun status(): HttpStatusCode? = applicationResponse.status()

    override fun status(value: HttpStatusCode) {
        applicationResponse.status(value)
    }

    @UseHttp2Push
    override fun push(builder: ResponsePushBuilder): Unit = applicationResponse.push(builder)
}

/**
 * A single act of communication between a client and server that is handled in [RoutingRoot].
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.routing.RoutingCall)
 *
 * @see [io.ktor.server.request.ApplicationRequest]
 * @see [io.ktor.server.response.ApplicationResponse]
 */
public class RoutingCall internal constructor(
    /**
     * The original [ApplicationCall] that is being handled.
     */
    public val pipelineCall: RoutingPipelineCall
) : ApplicationCall {

    init {
        // The query is decoded lazily, but a bad '%' escape must still fail the call before its handler runs
        val uri = pipelineCall.request.uri
        val query = uri.indexOf('?')
        if (query >= 0 && uri.indexOf('%', query) >= 0) {
            pipelineCall.engineCall.parameters.names()
        }
    }

    override val coroutineContext: CoroutineContext
        get() = pipelineCall.coroutineContext

    private var routingRequest: RoutingRequest? = null
    private var routingResponse: RoutingResponse? = null

    public override val request: RoutingRequest
        get() = routingRequest ?: RoutingRequest(
            pathVariables = pipelineCall.pathParameters,
            request = pipelineCall.request,
            call = this
        ).also { routingRequest = it }

    public override val response: RoutingResponse
        get() = routingResponse ?: RoutingResponse(
            applicationResponse = pipelineCall.response,
            call = this
        ).also { routingResponse = it }

    public override val attributes: Attributes = pipelineCall.attributes
    public override val application: Application = pipelineCall.application

    public override val parameters: Parameters get() = pipelineCall.parameters
    public val pathParameters: Parameters = pipelineCall.pathParameters
    public val queryParameters: Parameters get() = pipelineCall.engineCall.parameters
    public val route: RoutingNode = pipelineCall.route

    override suspend fun <T> receive(typeInfo: TypeInfo): T = pipelineCall.receive(typeInfo)

    @Deprecated(
        "Use 'receive<T>(typeInfo)' with nullable T instead",
        replaceWith = ReplaceWith("receive<T?>(typeInfo)")
    )
    override suspend fun <T> receiveNullable(typeInfo: TypeInfo): T? = pipelineCall.receiveNullable(typeInfo)

    override suspend fun respond(message: Any?, typeInfo: TypeInfo?) {
        pipelineCall.respond(message, typeInfo)
    }
}

/**
 * The context of a [RoutingHandler] that is used to handle a [RoutingCall].
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.routing.RoutingContext)
 */
@Suppress("ktlint:standard:no-consecutive-comments")
// TODO KTOR-8809: Uncomment the annotation
// @KtorDsl
public class RoutingContext(
    public val call: RoutingCall
)

/**
 * Creates a [RoutingContext] for this routing call.
 *
 * This function is intended for use by Ktor internal code only.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.routing.toRoutingContext)
 *
 * @throws IllegalStateException if this call is neither a [RoutingCall] nor a [RoutingPipelineCall].
 */
@InternalAPI
public fun ApplicationCall.toRoutingContext(): RoutingContext = when (this) {
    is RoutingCall -> RoutingContext(call = this)
    is RoutingPipelineCall -> RoutingContext(call = routingCall)
    else -> error("Expected a routing call, but got ${this::class.simpleName}")
}

/**
 * A function that handles a [RoutingCall].
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.routing.RoutingHandler)
 */
public typealias RoutingHandler = suspend RoutingContext.() -> Unit

/**
 * A builder for a routing tree.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.routing.Route)
 */
@Suppress("ktlint:standard:no-consecutive-comments")
// TODO KTOR-8809: Uncomment the annotation
// @KtorDsl
public interface Route : TreeLike<Route> {
    /**
     * The containing application's environment.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.routing.Route.environment)
     */
    public val environment: ApplicationEnvironment

    /**
     * Key-value store of route metadata, scoped to the lifetime of the application.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.routing.Route.attributes)
     */
    public val attributes: Attributes

    /**
     * Optional selector for filtering on requests.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.routing.Route.selector)
     */
    public val selector: RouteSelector? get() = null

    /**
     * Children of the current route.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.routing.Route.children)
     */
    override val children: Iterable<Route> get() = emptyList()

    /**
     * Installs a handler into this route which is called when the route is selected for a call.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.routing.Route.handle)
     */
    public fun handle(body: RoutingHandler)

    /**
     * Creates a child node in this node with a given [selector] or returns an existing one with the same selector.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.routing.Route.createChild)
     */
    public fun createChild(selector: RouteSelector): Route

    /**
     * Gets a plugin instance for this pipeline, or fails with [MissingApplicationPluginException]
     * if the plugin is not installed.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.routing.Route.plugin)
     *
     * @throws MissingApplicationPluginException
     * @param plugin [Plugin] to lookup
     * @return an instance of a plugin
     */
    public fun <F : Any> plugin(plugin: Plugin<*, *, F>): F

    /**
     * Installs a [plugin] into this route, if it is not yet installed.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.routing.Route.install)
     *
     * @return an instance of a plugin
     */
    public fun <B : Any, F : Any> install(
        plugin: Plugin<ApplicationCallPipeline, B, F>,
        configure: B.() -> Unit = {}
    ): F
}

/**
 * A builder for a routing tree root.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.routing.Routing)
 */
public interface Routing : Route {

    /**
     * Registers a function used to trace route resolution.
     * Might be useful if you need to understand why a route isn't executed.
     * To learn more, see [Tracing routes](https://ktor.io/docs/tracing-routes.html).
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.routing.Routing.trace)
     */
    public fun trace(block: (RoutingResolveTrace) -> Unit)
}

/**
 * Return list of endpoints with handlers under this route.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.routing.getAllRoutes)
 */
public fun RoutingNode.getAllRoutes(): List<RoutingNode> {
    val endpoints = mutableListOf<RoutingNode>()
    getAllRoutes(endpoints)
    return endpoints
}

private fun RoutingNode.getAllRoutes(endpoints: MutableList<RoutingNode>) {
    if (handlers.isNotEmpty()) {
        endpoints.add(this)
    }
    children.forEach { it.getAllRoutes(endpoints) }
}

/**
 * String representation of the path matched by this route.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.routing.path)
 */
public val Route.path: String
    get() = path()

/**
 * Constructs the full path of the routing node by combining the path of the parent node
 * and the formatted path of this node's selector, using the provided format.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.routing.path)
 *
 * @param format formats each selector in the node's lineage. Defaults to [RoutePathFormat.Default].
 * @return the full path of the routing node as a string.
 */
public fun Route.path(format: RoutePathFormat = RoutePathFormat.Default): String {
    val parentPath = parent?.path(format)
    val pathComponent = selector as? RoutePathComponent ?: return parentPath.orEmpty()
    val formattedPath = format.format(pathComponent)
    return when {
        parentPath == null -> formattedPath
        formattedPath.isEmpty() -> parentPath
        parentPath.endsWith('/') || formattedPath.startsWith('/') -> "$parentPath$formattedPath"
        else -> "$parentPath/$formattedPath"
    }
}

@Deprecated("Please use route scoped plugins instead")
public fun Route.intercept(
    phase: PipelinePhase,
    block: suspend PipelineContext<Unit, PipelineCall>.(Unit) -> Unit
) {
    (this as RoutingNode).intercept(phase, block)
}

@Deprecated("Please use route scoped plugins instead")
public fun Route.insertPhaseAfter(reference: PipelinePhase, phase: PipelinePhase) {
    (this as RoutingNode).insertPhaseAfter(reference, phase)
}

@Deprecated("Please use route scoped plugins instead")
public fun Route.insertPhaseBefore(reference: PipelinePhase, phase: PipelinePhase) {
    (this as RoutingNode).insertPhaseBefore(reference, phase)
}
