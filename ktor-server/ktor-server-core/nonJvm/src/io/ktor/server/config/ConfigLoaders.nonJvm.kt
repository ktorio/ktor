/*
 * Copyright 2014-2025 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.config

import io.ktor.server.engine.*
import kotlinx.io.files.*

internal actual val CONFIG_PATH: List<String>
    get() = listOfNotNull(
        getEnvironmentProperty("CONFIG_FILE")
    )

internal actual fun configExists(path: String): Boolean = SystemFileSystem.exists(Path(path))

/**
 * List of all registered [ConfigLoader] implementations.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.config.configLoaders)
 */
public actual val configLoaders: List<ConfigLoader>
    get() = _configLoaders

@Suppress("ObjectPropertyName")
private val _configLoaders: MutableList<ConfigLoader> = mutableListOf()

public fun addConfigLoader(loader: ConfigLoader) {
    _configLoaders.add(loader)
}
