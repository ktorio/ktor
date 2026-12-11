package io.ktor.compiler.runners

import io.ktor.compiler.generated.TestDataLibraries
import io.ktor.compiler.services.*
import org.jetbrains.kotlin.compiler.plugin.devkit.runners.BackportedJvmBlackBoxCodegenTestBase
import org.jetbrains.kotlin.compiler.plugin.devkit.services.configureTestDataLibrary
import org.jetbrains.kotlin.test.FirParser
import org.jetbrains.kotlin.test.directives.ConfigurationDirectives.WITH_STDLIB
import org.jetbrains.kotlin.test.directives.JvmEnvironmentConfigurationDirectives.FULL_JDK

open class AbstractOpenapiTest : BackportedJvmBlackBoxCodegenTestBase(
    {
        defaultDirectives {
            +FULL_JDK
            +WITH_STDLIB
        }

        configureTestDataLibrary(TestDataLibraries.ktor) { true }
        useCustomRuntimeClasspathProviders(::KotlinReflectRuntimeClasspathProvider)
        useConfigurators(
            ::OpenApiRegistrarConfigurator,
            ::SerializationPluginConfigurator,
        )
        useAdditionalSourceProviders(::KtorOpenApiTestAdditionalSources)
    },
    parser = FirParser.LightTree,
)
