/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.tests.http.content

import io.ktor.http.*
import io.ktor.server.http.content.*
import io.ktor.utils.io.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.jar.JarFile
import java.util.zip.ZipEntry
import kotlin.test.*

class JarFileContentTest {

    private val jarFile = File(requireNotNull(javaClass.classLoader.getResource("testjar.jar")).toURI())

    @Test
    fun `construction closes jar used to read metadata`() {
        val jars = mutableListOf<TrackingJarFile>()

        content(jars)

        assertEquals(1, jars.size)
        assertTrue(jars.single().closed)
    }

    @Test
    fun `reading content closes each jar opened for the channel`() = runBlocking {
        val jars = mutableListOf<TrackingJarFile>()
        val content = content(jars)

        repeat(2) {
            assertEquals("test\n", content.readFrom().readBuffer().readText())
            assertTrue(jars.last().closed)
        }

        assertEquals(3, jars.size)
        assertTrue(jars.all { it.closed })
    }

    @Test
    fun `cancelling channel closes jar`() = runBlocking {
        val jars = mutableListOf<TrackingJarFile>()
        val content = content(jars)
        val channel = content.readFrom()
        val readJar = jars.last()

        channel.cancel()
        withTimeout(5_000) {
            while (!readJar.closed) {
                delay(1)
            }
        }
    }

    @Test
    fun `missing resource does not leave jar open`() {
        val jars = mutableListOf<TrackingJarFile>()
        val content = content(jars, "missing")

        assertFailsWith<IOException> { content.readFrom() }

        assertTrue(jars.all { it.closed })
    }

    @Test
    fun `failure to open entry stream closes jar`() {
        val jars = mutableListOf<TrackingJarFile>()
        val content = JarFileContent(jarFile, "testdir/testfile", ContentType.Text.Plain) { file ->
            TrackingJarFile(file, failToOpenStream = jars.isNotEmpty()).also(jars::add)
        }

        assertFailsWith<IOException> { content.readFrom() }

        assertTrue(jars.all { it.closed })
    }

    private fun content(jars: MutableList<TrackingJarFile>, resourcePath: String = "testdir/testfile") =
        JarFileContent(jarFile, resourcePath, ContentType.Text.Plain) { file ->
            TrackingJarFile(file).also(jars::add)
        }

    private class TrackingJarFile(file: File, private val failToOpenStream: Boolean = false) : JarFile(file) {
        var closed: Boolean = false
            private set

        override fun close() {
            closed = true
            super.close()
        }

        override fun getInputStream(entry: ZipEntry): InputStream {
            if (failToOpenStream) throw IOException("Failed to open entry stream")
            return super.getInputStream(entry)
        }
    }
}
