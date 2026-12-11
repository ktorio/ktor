/*
 * Copyright 2014-2025 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

import org.gradle.api.plugins.ExtensionAware

val kotlinExtension = extensions.getByName("kotlin") as ExtensionAware
val legacyAbiValidation = kotlinExtension.extensions.findByName("abiValidation")
if (legacyAbiValidation != null) {
    val enabledProperty = legacyAbiValidation.javaClass.getMethod("getEnabled").invoke(legacyAbiValidation)
    enabledProperty.javaClass.getMethod("set", Any::class.java).invoke(enabledProperty, true)
} else {
    val abiValidationGetter = kotlinExtension.javaClass.methods.firstOrNull {
        it.name == "getAbiValidation" && it.parameterCount == 0
    } ?: error("Kotlin Gradle Plugin does not expose ABI validation")
    abiValidationGetter.invoke(kotlinExtension)
}
