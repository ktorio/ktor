/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml.routing

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.util.*

/**
 * An endpoint whose URL is given to the identity provider.
 *
 * @property routePath path of the route, relative to the application root path.
 */
internal sealed class SamlEndpoint(val routePath: String) {
    abstract fun url(call: ApplicationCall): String

    class Relative(routePath: String, private val rootPath: String) : SamlEndpoint(routePath) {
        override fun url(call: ApplicationCall): String = call.url {
            encodedPath = rootPath + routePath
            parameters.clear()
            fragment = ""
        }
    }

    class Absolute(routePath: String, private val url: String) : SamlEndpoint(routePath) {
        override fun url(call: ApplicationCall): String = url
    }

    companion object {
        /**
         * @param value a path such as `/saml/okta/acs`, or an absolute HTTP(S) URL.
         * @param rootPath the application root path, which the path of an absolute URL must start with.
         */
        fun parse(value: String, rootPath: String): SamlEndpoint {
            if (value.startsWith("/")) {
                return Relative(samlRoutePath(value), rootPath)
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
            val routePath = path.removePrefix(rootPath)
            return Absolute(routePath, url = value)
        }
    }
}

/**
 * Validates a route path: it must start with `/` and must not include a query or a fragment.
 */
internal fun samlRoutePath(path: String): String {
    require(path.startsWith("/") && '?' !in path && '#' !in path) {
        "SAML route path must start with '/' and must not include a query or a fragment, but was $path"
    }
    return path
}

/** The application root path in the form `/prefix`, or an empty string when there is none. */
internal fun Application.samlRootPath(): String = rootPath.trim('/').let { if (it.isEmpty()) "" else "/$it" }
