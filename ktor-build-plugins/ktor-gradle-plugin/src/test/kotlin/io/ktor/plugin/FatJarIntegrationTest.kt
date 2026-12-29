/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.plugin

import org.junit.jupiter.api.Test
import java.io.File
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import kotlin.test.assertContains
import io.ktor.plugin.KtorGradlePlugin.Companion.VERSION as KTOR_VERSION

class FatJarIntegrationTest : IntegrationTest() {

    @Test
    fun `buildFatJar merges META-INF service files from dependencies`() {
        val serviceFile = "META-INF/services/com.example.MyService"
        writeJarWithEntry(file("libs/lib-a.jar"), serviceFile, "com.example.ProviderA\n")
        writeJarWithEntry(file("libs/lib-b.jar"), serviceFile, "com.example.ProviderB\n")
        file("repo/io/ktor/ktor-bom/$KTOR_VERSION/ktor-bom-$KTOR_VERSION.pom").writeText(
            """
            <project>
              <modelVersion>4.0.0</modelVersion>
              <groupId>io.ktor</groupId>
              <artifactId>ktor-bom</artifactId>
              <version>$KTOR_VERSION</version>
              <packaging>pom</packaging>
            </project>
            """.trimIndent()
        )

        buildFile.writeGradle(
            APPLY_KOTLIN_JVM_AND_KTOR,
            """
            repositories {
                exclusiveContent {
                    forRepository {
                        maven(file("repo"))
                    }
                    filter {
                        includeModule("io.ktor", "ktor-bom")
                    }
                }
                mavenCentral()
            }

            application {
                mainClass.set("MainKt")
            }

            dependencies {
                implementation(files("libs/lib-a.jar", "libs/lib-b.jar"))
            }
            """,
        )

        runBuild("buildFatJar")

        val fatJar = projectDir.resolve("build/libs/test-all.jar")
        val providers = JarFile(fatJar).use { jar ->
            val entry = jar.getJarEntry(serviceFile)
                ?: error("$serviceFile is missing from the fat jar")
            jar.getInputStream(entry).bufferedReader().readLines()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
        }

        assertContains(providers, "com.example.ProviderA")
        assertContains(providers, "com.example.ProviderB")
    }

    private fun writeJarWithEntry(jarFile: File, @Suppress("SameParameterValue") entryName: String, content: String) {
        JarOutputStream(jarFile.outputStream()).use { jos ->
            jos.putNextEntry(JarEntry(entryName))
            jos.write(content.toByteArray(Charsets.UTF_8))
            jos.closeEntry()
        }
    }
}
