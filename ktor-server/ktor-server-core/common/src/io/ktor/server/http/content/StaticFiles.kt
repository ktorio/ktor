/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.http.content

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.LastModifiedVersion
import io.ktor.http.content.OutgoingContent
import io.ktor.http.content.versions
import io.ktor.http.defaultForFilePath
import io.ktor.server.request.acceptEncodingItems
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.util.normalizePathComponents
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ExperimentalKtorApi
import io.ktor.utils.io.files.byteReadChannel
import kotlinx.io.IOException
import kotlinx.io.files.FileSystem
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem

/**
 * Serves files from [localPath] under [remotePath], including available pre-compressed versions.
 *
 * @param remotePath the route path at which files are served.
 * @param localPath the local directory containing files to serve.
 * @return the route serving the files.
 */
@ExperimentalKtorApi
public fun Route.staticFiles(remotePath: String, localPath: Path, fileSystem: FileSystem = SystemFileSystem): Route {
    val compressedFiles = findCompressedEncodings(fileSystem, localPath)
    val compressedEncodings = compressedFiles.encodings

    return route(remotePath) {
        get("{$staticFilesPathParameter...}") {
            val segments = call.parameters.getAll(staticFilesPathParameter)
                ?.normalizePathComponents()
                ?.takeIf { it.isNotEmpty() } ?: return@get
            val path = Path(localPath, *segments.toTypedArray())

            val acceptedEncodings = if (compressedEncodings.isEmpty()) {
                emptyList()
            } else {
                call.request.acceptEncodingItems()
            }
            fun CompressedFileEncoding.isRefused() =
                acceptedEncodings.none { it.quality > 0.0 && it.value.equals(encoding, ignoreCase = true) }
            var selectedEncoding: CompressedFileEncoding? = null
            var responsePath = path
            var responseMetadata = fileSystem.regularFileMetadataOrNull(path)
            for (encoding in compressedEncodings) {
                if (encoding.isRefused()) {
                    continue
                }

                val encodedPath = Path("$path${encoding.suffix}")
                if (encodedPath !in compressedFiles.paths) continue

                val encodedMetadata = fileSystem.regularFileMetadataOrNull(encodedPath)
                if (encodedMetadata != null) {
                    responsePath = encodedPath
                    responseMetadata = encodedMetadata
                    selectedEncoding = encoding
                    break
                }
            }

            val metadata = responseMetadata ?: run {
                call.respond(HttpStatusCode.NotFound)
                return@get
            }

            if (compressedEncodings.isNotEmpty()) {
                call.response.headers.append(HttpHeaders.Vary, HttpHeaders.AcceptEncoding)
            }
            selectedEncoding?.let { encoding ->
                call.response.headers.append(HttpHeaders.ContentEncoding, encoding.encoding)
                call.suppressCompression()
            }

            call.respond(object : OutgoingContent.ReadChannelContent() {
                override val contentType: ContentType = ContentType.defaultForFilePath(segments.last())
                override val contentLength: Long = metadata.size

                init {
                    fileSystem.lastModifiedVersion(responsePath)?.let { versions += it }
                }

                override fun readFrom(): ByteReadChannel =
                    fileSystem.byteReadChannel(responsePath, 0L..<metadata.size)

                override fun readFrom(range: LongRange): ByteReadChannel =
                    fileSystem.byteReadChannel(responsePath, range)
            })
        }
    }
}

private data class CompressedFileEncoding(val extension: String, val encoding: String) {
    val suffix: String = ".$extension"
}

private data class CompressedFileSizes(var compressed: Long = 0L, var original: Long = 0L)

private data class CompressedFiles(val encodings: List<CompressedFileEncoding>, val paths: Set<Path>)

private val supportedCompressedEncodings = listOf(
    CompressedFileEncoding("zst", "zstd"),
    CompressedFileEncoding("br", "br"),
    CompressedFileEncoding("gz", "gzip"),
    CompressedFileEncoding("deflate", "deflate")
)

private fun findCompressedEncodings(fileSystem: FileSystem, localPath: Path): CompressedFiles {
    val sizes = mutableMapOf<CompressedFileEncoding, CompressedFileSizes>()
    val paths = mutableSetOf<Path>()

    fun scan(directory: Path) {
        val entries = try {
            fileSystem.list(directory)
        } catch (_: IOException) {
            return
        }

        for (entry in entries) {
            val metadata = try {
                fileSystem.metadataOrNull(entry)
            } catch (_: IOException) {
                null
            } ?: continue

            if (metadata.isDirectory) {
                scan(entry)
                continue
            }
            if (!metadata.isRegularFile) continue

            val entryName = entry.toString()
            for (encoding in supportedCompressedEncodings) {
                val suffix = encoding.suffix
                if (!entryName.endsWith(suffix)) continue
                paths += entry

                val originalPath = Path(entryName.removeSuffix(suffix))
                val originalMetadata = try {
                    fileSystem.metadataOrNull(originalPath)
                } catch (_: IOException) {
                    null
                } ?: continue
                if (!originalMetadata.isRegularFile) continue

                val compressedSize = metadata.size ?: continue
                val originalSize = originalMetadata.size ?: continue
                val encodingSizes = sizes.getOrPut(encoding) { CompressedFileSizes() }
                encodingSizes.compressed += compressedSize
                encodingSizes.original += originalSize
            }
        }
    }

    scan(localPath)

    return CompressedFiles(
        encodings = supportedCompressedEncodings
            .filter { it in sizes }
            .sortedBy { encoding ->
                val encodingSizes = sizes.getValue(encoding)
                if (encodingSizes.original == 0L) {
                    encodingSizes.compressed.toDouble()
                } else {
                    encodingSizes.compressed.toDouble() / encodingSizes.original
                }
            },
        paths = paths
    )
}

private fun FileSystem.regularFileMetadataOrNull(path: Path) = try {
    metadataOrNull(path)?.takeIf { it.isRegularFile }
} catch (_: IOException) {
    null
}

internal expect fun FileSystem.lastModifiedVersion(path: Path): LastModifiedVersion?

private const val staticFilesPathParameter = "static-files-path"
