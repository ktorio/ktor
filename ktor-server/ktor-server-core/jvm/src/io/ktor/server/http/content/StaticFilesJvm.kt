/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.http.content

import io.ktor.http.content.LastModifiedVersion
import kotlinx.io.files.FileSystem
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import java.nio.file.Files
import java.nio.file.Paths

internal actual fun FileSystem.lastModifiedVersion(path: Path): LastModifiedVersion? {
    if (this !== SystemFileSystem) return null
    val lastModified = runCatching { Files.getLastModifiedTime(Paths.get(path.toString())).toMillis() }
        .getOrNull() ?: return null
    return LastModifiedVersion(lastModified)
}
