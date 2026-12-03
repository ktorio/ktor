/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml.protocol

internal open class SamlValidationException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * No credential of the identity provider metadata verifies the signature. The cause can be a signing key that
 * the identity provider changed after the metadata was fetched.
 */
internal class SamlSignatureVerificationException(message: String) : SamlValidationException(message)

/**
 * Checks if [value] is not null, throwing [SamlValidationException] with a message from [lazyMessage] if it is null.
 */
internal inline fun <T : Any> samlRequire(value: T?, crossinline lazyMessage: () -> String): T {
    return value ?: throw SamlValidationException(lazyMessage())
}

/** Throws [SamlValidationException] with [lazyMessage] unless [value] is `true`. */
internal inline fun samlAssert(value: Boolean, crossinline lazyMessage: () -> String) {
    if (!value) {
        throw SamlValidationException(lazyMessage())
    }
}

internal inline fun <T> withValidationException(crossinline block: () -> T): T {
    try {
        return block()
    } catch (e: SamlValidationException) {
        throw e
    } catch (e: Exception) {
        throw SamlValidationException("SAML validation failed", e)
    }
}
