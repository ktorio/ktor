/*
 * Copyright 2014-2025 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.engine.cio

import io.ktor.client.engine.ProxyConfig
import io.ktor.http.Url

internal expect fun lookupGlobalProxy(url: Url): ProxyConfig?

/**
 * Whether this configuration requires a direct connection, without any proxy.
 */
internal expect val ProxyConfig.isDirect: Boolean
