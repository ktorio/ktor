package io.ktor.compiler.services

import org.jetbrains.kotlin.test.services.TestServices
import org.jetbrains.kotlin.test.services.testInfo

object KtorTestEnvironmentProperties {
    val samplesLocation by lazy {
        System.getProperty("testSamples.location")
            ?: error("'testSamples.location' is not set")
    }
    val replaceSnapshots by lazy {
        System.getProperty("testSamples.replaceSnapshots")?.toBoolean() ?: false
    }
    val TestServices.openApiOutputFile: String get() {
        val testCase = testInfo.methodName.removePrefix("test")
        return "$samplesLocation/openapi/$testCase.actual.json"
    }
    val TestServices.openApiExpectedFile: String get() {
        val testCase = testInfo.methodName.removePrefix("test")
        return "$samplesLocation/openapi/$testCase.expected.json"
    }
}
