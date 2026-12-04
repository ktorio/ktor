/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.routing

/**
 * Adds lower priority to a route so that it can be used as a fallback.
 * Consumes no segments; used by static content routes.
 */
internal object StaticContentSelector : RouteSelector() {

    override fun tryEvaluate(context: RoutingResolveContext, segmentIndex: Int): RouteSelectorEvaluation =
        RouteSelectorEvaluation.Success(quality = RouteSelectorEvaluation.qualityTailcard)

    override suspend fun evaluate(context: RoutingResolveContext, segmentIndex: Int): RouteSelectorEvaluation =
        tryEvaluate(context, segmentIndex)

    override fun toString(): String = "(static-content)"
}
