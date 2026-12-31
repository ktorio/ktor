/*
 * Copyright 2014-2022 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.tests.config

import io.ktor.server.application.*
import io.ktor.server.config.*
import kotlinx.serialization.*
import java.nio.file.*
import kotlin.io.path.*
import kotlin.test.*

class ConfigJvmTest {

    @Test
    fun testLoadFromResources() {
        System.clearProperty("config.file")
        System.setProperty("config.resource", "custom.config.conf")
        val config = ConfigLoader.load()

        assertEquals(4242, config.port)
    }

    @Test
    fun testLoadYamlFromResources() {
        System.clearProperty("config.file")
        System.setProperty("config.resource", "custom.config.yaml")
        val config = ConfigLoader.load()

        assertEquals(4244, config.port)
    }

    @Test
    fun testLoadFromFile() {
        val file = Files.createTempFile("ConfigJvmTest", "my.config.conf")
        file.writeText(
            """
            ktor {
                deployment {
                    port = 4243
                }
            }
            """.trimIndent()
        )

        System.clearProperty("config.resource")
        System.setProperty("config.file", file.absolutePathString())
        val config = ConfigLoader.load()

        assertEquals(4243, config.port)
    }

    @Test
    fun testLoadYamlFromFileAsRootSerializable() {
        val file = Files.createTempFile("ConfigJvmTest", "my.config.yaml")
        file.writeText(
            """
            host: "127.0.0.1"
            port: "9000"
            """.trimIndent()
        )

        val config = ApplicationConfig(file.absolutePathString()).getAs<RootConfig>()
        assertEquals(RootConfig(host = "127.0.0.1", port = 9000), config)
    }

    @Test
    fun `existing file without suitable loader is reported`() {
        val path = Files.createTempFile("ConfigJvmTest", "my.config.toml").absolutePathString()

        val exception = assertFailsWith<ApplicationConfigurationException> { ConfigLoader.load(path) }
        assertContains(exception.message!!, "No config loader found for '$path'")
        assertContains(exception.message!!, "HoconConfigLoader")
    }

    @Test
    fun `existing file from system property without suitable loader is reported`() {
        val path = Files.createTempFile("ConfigJvmTest", "my.config.toml").absolutePathString()

        System.clearProperty("config.resource")
        System.setProperty("config.file", path)
        try {
            val exception = assertFailsWith<ApplicationConfigurationException> { ConfigLoader.load() }
            assertContains(exception.message!!, "No config loader found for '$path'")
        } finally {
            System.clearProperty("config.file")
        }
    }

    @Test
    fun `missing file results in empty config`() {
        assertEquals(emptySet(), ConfigLoader.load("missing.config.yaml").keys())
    }

    @Serializable
    data class RootConfig(
        val host: String,
        val port: Int
    )
}
