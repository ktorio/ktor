/*
* Copyright 2014-2021 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
*/

package io.ktor.client.plugins

import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.plugins.api.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.events.*
import io.ktor.http.*
import io.ktor.util.logging.*
import io.ktor.utils.io.*

private val ALLOWED_FOR_REDIRECT: Set<HttpMethod> = setOf(HttpMethod.Get, HttpMethod.Head)

private val CROSS_AUTHORITY_REDIRECT_STRIPPED_HEADERS: Set<String> =
    setOf(HttpHeaders.Authorization, HttpHeaders.Cookie)

private val LOGGER = KtorSimpleLogger("io.ktor.client.plugins.HttpRedirect")

/**
 * Occurs when receiving a response with a redirect message.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.HttpResponseRedirectEvent)
 */
public val HttpResponseRedirectEvent: EventDefinition<HttpResponse> = EventDefinition()

/**
 * A configuration for the [HttpRedirect] plugin.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.HttpRedirectConfig)
 */
@KtorDsl
public class HttpRedirectConfig {

    /**
     * Checks whether the HTTP method is allowed for the redirect.
     * Only [HttpMethod.Get] and [HttpMethod.Head] are allowed for implicit redirection.
     *
     * Please note: changing this flag could lead to security issues, consider changing the request URL instead.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.HttpRedirectConfig.checkHttpMethod)
     */
    public var checkHttpMethod: Boolean = true

    /**
     * `true` allows a client to make a redirect with downgrading from HTTPS to plain HTTP.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.HttpRedirectConfig.allowHttpsDowngrade)
     */
    public var allowHttpsDowngrade: Boolean = false
}

@OptIn(InternalAPI::class)
public val HttpRedirect: ClientPlugin<HttpRedirectConfig> = createClientPlugin(
    "HttpRedirect",
    ::HttpRedirectConfig
) {

    val checkHttpMethod: Boolean = pluginConfig.checkHttpMethod
    val allowHttpsDowngrade: Boolean = pluginConfig.allowHttpsDowngrade

    suspend fun Send.Sender.handleCall(
        context: HttpRequestBuilder,
        origin: HttpClientCall,
        allowHttpsDowngrade: Boolean,
        client: HttpClient
    ): HttpClientCall {
        if (!origin.response.status.isRedirect()) return origin

        var call = origin
        var requestBuilder = context
        val originProtocol = origin.request.url.protocol
        val originAuthority = requestBuilder.url.authority

        while (true) {
            client.monitor.raise(HttpResponseRedirectEvent, call.response)

            val location = call.response.headers[HttpHeaders.Location]
            LOGGER.trace("Received redirect response to $location for request ${context.url}")

            requestBuilder = HttpRequestBuilder().apply {
                takeFromWithExecutionContext(requestBuilder)
                url.parameters.clear()

                location?.let { url.takeFrom(it) }

                /**
                 * Disallow redirect with a security downgrade.
                 */
                if (!allowHttpsDowngrade && originProtocol.isSecure() && !url.protocol.isSecure()) {
                    LOGGER.trace("Can not redirect ${context.url} because of security downgrade")
                    return call
                }

                if (originAuthority != url.authority) {
                    CROSS_AUTHORITY_REDIRECT_STRIPPED_HEADERS.forEach { headers.remove(it) }
                    LOGGER.trace {
                        "Removing credential headers for cross-authority redirect: " +
                            "$originAuthority -> ${url.buildString()}"
                    }
                }
            }

            call = proceed(requestBuilder)
            if (!call.response.status.isRedirect()) return call
        }
    }

    on(Send) { request ->
        val origin = proceed(request)
        if (checkHttpMethod && origin.request.method !in ALLOWED_FOR_REDIRECT) {
            return@on origin
        }

        handleCall(request, origin, allowHttpsDowngrade, client)
    }
}

private fun HttpStatusCode.isRedirect(): Boolean = when (value) {
    HttpStatusCode.MovedPermanently.value,
    HttpStatusCode.Found.value,
    HttpStatusCode.TemporaryRedirect.value,
    HttpStatusCode.PermanentRedirect.value,
    HttpStatusCode.SeeOther.value -> true

    else -> false
}
