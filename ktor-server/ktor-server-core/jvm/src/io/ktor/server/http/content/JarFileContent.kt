/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.http.content

import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.util.cio.*
import io.ktor.utils.io.*
import io.ktor.utils.io.jvm.javaio.*
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.jar.JarFile

/**
 * Represents an [OutgoingContent] for a resource inside a Jar file
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.http.content.JarFileContent)
 *
 * @param jarFile is an instance of [File] representing a Jar
 * @param resourcePath is an instance of a resource inside a Jar file
 */
public class JarFileContent internal constructor(
    public val jarFile: File,
    public val resourcePath: String,
    override val contentType: ContentType,
    private val openJar: (File) -> JarFile
) : OutgoingContent.ReadChannelContent() {

    private val normalized = File(resourcePath).normalize().toString().replace(File.separatorChar, '/')
    private val jarEntry: JarEntryMetadata?

    public constructor(jarFile: File, resourcePath: String, contentType: ContentType) : this(
        jarFile,
        resourcePath,
        contentType,
        ::JarFile
    )

    public val isFile: Boolean by lazy(LazyThreadSafetyMode.NONE) { jarEntry?.isDirectory?.not() ?: false }

    public constructor(zipFilePath: Path, resourcePath: String, contentType: ContentType) : this(
        zipFilePath.toFile(),
        resourcePath,
        contentType
    )

    init {
        require(!normalized.startsWith("..")) { "Bad resource relative path $resourcePath" }
        jarEntry = openJar(jarFile).use { jar ->
            jar.getJarEntry(resourcePath)?.let {
                JarEntryMetadata(it.size, it.lastModifiedTime, it.isDirectory)
            }
        }
        jarEntry?.let { versions += LastModifiedVersion(it.lastModifiedTime) }
    }

    override val contentLength: Long? get() = jarEntry?.size

    override fun readFrom(): ByteReadChannel =
        openJarInputStream().toByteReadChannel(pool = KtorDefaultPool)

    private fun openJarInputStream(): InputStream {
        val jar = openJar(jarFile)
        val input = try {
            val entry = jar.getJarEntry(resourcePath) ?: throw IOException("Resource $normalized not found")
            jar.getInputStream(entry)
        } catch (cause: Throwable) {
            try {
                jar.close()
            } catch (closeCause: Throwable) {
                cause.addSuppressed(closeCause)
            }
            throw cause
        }
        return JarFileInputStream(jar, input)
    }

    private data class JarEntryMetadata(val size: Long, val lastModifiedTime: FileTime, val isDirectory: Boolean)
}

private class JarFileInputStream(val jarFile: JarFile, delegate: InputStream) : FilterInputStream(delegate) {
    override fun close() {
        jarFile.use { super.close() }
    }
}
