/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml.routing

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.routing.*
import io.ktor.server.util.*

/**
 * An endpoint whose URL is given to the identity provider. It is configured as a path, and then its URL follows
 * the scheme, host, and port of each request, or as an absolute URL, which is used as is.
 *
 * @property routePath path of the route, relative to the application root path.
 */
internal class SamlEndpoint private constructor(
    val routePath: String,
    private val rootPath: String,
    private val fixedUrl: String?,
) {
    context(ctx: RoutingContext)
    fun url(): String = fixedUrl ?: ctx.call.url {
        encodedPath = rootPath + routePath
        parameters.clear()
        fragment = ""
    }

    companion object {
        /**
         * @param value a path such as `/saml/okta/acs`, or an absolute HTTP(S) URL.
         * @param rootPath the application root path, which the path of an absolute URL must start with.
         */
        fun parse(value: String, rootPath: String): SamlEndpoint {
            if (value.startsWith("/")) {
                return SamlEndpoint(samlRoutePath(value), rootPath, fixedUrl = null)
            }
            val url = runCatching { Url(value) }.getOrNull()
            require(url != null && url.protocol.name in listOf("http", "https") && url.user == null) {
                "SAML endpoint must be a path that starts with '/' or an absolute HTTP(S) URL, but was $value"
            }
            require(url.encodedQuery.isEmpty() && url.encodedFragment.isEmpty()) {
                "SAML endpoint URL must not include a query or a fragment, but was $value"
            }
            val path = url.encodedPath
            require(path.startsWith("$rootPath/")) {
                "SAML endpoint URL $value must be under the application root path $rootPath"
            }
            return SamlEndpoint(path.removePrefix(rootPath), rootPath, fixedUrl = value)
        }
    }
}

/** The application root path in the form `/prefix`, or an empty string when there is none. */
internal fun Application.samlRootPath(): String = rootPath.trim('/').let { if (it.isEmpty()) "" else "/$it" }
