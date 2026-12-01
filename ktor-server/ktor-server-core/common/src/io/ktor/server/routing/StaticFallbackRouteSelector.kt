/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.routing

import io.ktor.utils.io.InternalAPI

/**
 * Marks a static content route. It consumes no path segments, so it is transparent to routing resolution.
 */
@OptIn(InternalAPI::class)
internal object StaticContentSelector : TransparentRouteSelector() {

    override fun toString(): String = "(static-content)"
}
