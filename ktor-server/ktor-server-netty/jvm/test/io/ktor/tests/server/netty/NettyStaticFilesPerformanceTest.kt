/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.tests.server.netty

import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.http.content.*
import io.ktor.server.netty.*
import io.ktor.server.routing.*
import io.ktor.utils.io.*
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.io.files.Path
import java.io.File
import java.io.FileOutputStream
import java.util.zip.GZIPOutputStream
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.measureTime

@OptIn(ExperimentalKtorApi::class)
class NettyStaticFilesPerformanceTest {

    @Test
    fun `measure staticFiles through Netty`() = runBlocking {
        val directory = kotlin.io.path.createTempDirectory("ktor-netty-static-files-performance").toFile()
        val files = listOf(
            BenchmarkFile("file-12kb.bin", 12 * 1024),
            BenchmarkFile("file-100kb.bin", 100 * 1024),
            BenchmarkFile("file-2mb.bin", 2 * 1024 * 1024)
        )
        val requestCount = System.getProperty("ktor.staticFiles.benchmark.requests")?.toInt() ?: 50
        val rounds = System.getProperty("ktor.staticFiles.benchmark.rounds")?.toInt() ?: 3
        require(requestCount > 0) { "Benchmark request count must be positive" }
        require(rounds > 0) { "Benchmark rounds must be positive" }

        val server = embeddedServer(
            Netty,
            serverConfig {
                developmentMode = false
                module {
                    routing {
                        staticFiles("/async", Path(directory.path))
                        staticFiles("/blocking", directory) {
                            preCompressed(CompressedFileType.GZIP)
                        }
                    }
                }
            }
        ) {
            connector {
                host = "127.0.0.1"
                port = 0
            }
        }

        try {
            files.forEachIndexed { index, benchmarkFile ->
                val data = Random(index).nextBytes(ByteArray(benchmarkFile.size))
                File(directory, benchmarkFile.name).writeBytes(data)
                GZIPOutputStream(FileOutputStream(File(directory, "${benchmarkFile.name}.gz"))).use { it.write(data) }
            }

            server.start(wait = false)
            val connector = server.engine.resolvedConnectors().single()
            val baseUrl = "http://${connector.host}:${connector.port}"

            HttpClient(CIO).use { client ->
                val endpoints = listOf("async", "blocking")
                for (endpoint in endpoints) {
                    for (file in files) {
                        repeat(WARMUP_REQUESTS) {
                            checkResponse(client, "$baseUrl/$endpoint/${file.name}", file.size)
                        }
                    }
                }

                for (file in files) {
                    repeat(rounds) { round ->
                        val roundEndpoints = if (round % 2 == 0) endpoints else endpoints.reversed()
                        for (endpoint in roundEndpoints) {
                            val duration = measureTime {
                                coroutineScope {
                                    val semaphore = Semaphore(MAX_CONCURRENT_REQUESTS)
                                    repeat(requestCount) {
                                        launch {
                                            semaphore.withPermit {
                                                checkResponse(client, "$baseUrl/$endpoint/${file.name}", file.size)
                                            }
                                        }
                                    }
                                }
                            }
                            println(
                                "Netty $endpoint staticFiles ${file.size} bytes: " +
                                    "$requestCount requests in $duration (round ${round + 1}/$rounds)"
                            )
                        }
                    }
                }
            }
        } finally {
            server.stop(GRACE_PERIOD_MILLIS, TIMEOUT_MILLIS)
            directory.deleteRecursively()
        }
    }

    private suspend fun checkResponse(client: HttpClient, url: String, expectedSize: Int) {
        val response = client.get(url) {
            header(HttpHeaders.AcceptEncoding, "identity")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(expectedSize.toLong(), response.bodyAsChannel().discard())
    }

    private data class BenchmarkFile(val name: String, val size: Int)

    private companion object {
        const val WARMUP_REQUESTS = 20
        const val MAX_CONCURRENT_REQUESTS = 32
        const val GRACE_PERIOD_MILLIS = 100L
        const val TIMEOUT_MILLIS = 1000L
    }
}
