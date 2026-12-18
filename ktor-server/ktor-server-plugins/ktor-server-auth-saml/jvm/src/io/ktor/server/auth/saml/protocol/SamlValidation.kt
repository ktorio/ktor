/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml.protocol

import net.shibboleth.shared.xml.XMLParserException
import org.opensaml.core.xml.io.UnmarshallingException
import org.opensaml.saml.common.assertion.AssertionValidationException
import org.opensaml.xmlsec.encryption.support.DecryptionException
import java.io.IOException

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

/**
 * Runs [block], which decodes, parses, decrypts, or validates a message of the identity provider, and reports
 * the failures that a malformed message causes as [SamlValidationException]. Any other failure is a defect or
 * a configuration error and propagates unchanged.
 */
internal inline fun <T> withValidationException(block: () -> T): T {
    try {
        return block()
    } catch (cause: XMLParserException) {
        throw SamlValidationException("The SAML message is not well-formed XML", cause)
    } catch (cause: UnmarshallingException) {
        throw SamlValidationException("The SAML message has an unexpected structure", cause)
    } catch (cause: DecryptionException) {
        throw SamlValidationException("The SAML assertion cannot be decrypted", cause)
    } catch (cause: AssertionValidationException) {
        throw SamlValidationException("The SAML assertion cannot be validated", cause)
    } catch (cause: IOException) {
        throw SamlValidationException("The SAML message cannot be inflated", cause)
    }
}
