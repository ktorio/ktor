/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.http.content

import io.ktor.http.content.LastModifiedVersion
import kotlinx.io.files.FileSystem
import kotlinx.io.files.Path

internal actual fun FileSystem.lastModifiedVersion(path: Path): LastModifiedVersion? = null
