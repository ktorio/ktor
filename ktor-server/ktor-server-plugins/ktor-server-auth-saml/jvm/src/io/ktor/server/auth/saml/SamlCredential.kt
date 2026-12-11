/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml

import io.ktor.server.auth.saml.protocol.*
import io.ktor.utils.io.*
import kotlinx.serialization.Serializable
import org.opensaml.core.xml.schema.XSString
import org.opensaml.saml.saml2.core.Assertion
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.toKotlinInstant

/**
 * The validated identity and attributes extracted from a SAML assertion.
 *
 * An instance is passed to [SamlIdentityProviderConfig.onAuthenticated] after the assertion has been validated
 * (signature, conditions, audience, subject confirmation, replay). When sessions are enabled, it is also the value
 * stored in the login session and the principal of routes protected with [SamlIdentityProvider.session].
 *
 * @property nameId the subject's NameID — the unique identifier of the authenticated user.
 * @property nameIdFormat the `Format` of the NameID as the identity provider issued it, if present.
 * @property nameQualifier the `NameQualifier` of the NameID, if present.
 * @property spNameQualifier the `SPNameQualifier` of the NameID, if present.
 * @property issuer the assertion issuer (the IdP entity ID), if present.
 * @property attributes all attributes from the assertion's AttributeStatement, keyed by attribute name.
 * @property sessionIndex the session index from the AuthnStatement, used for Single Logout.
 * @property sessionExpiresAt the time after which the IdP no longer considers the session valid
 * (`SessionNotOnOrAfter`), if the IdP sent one. The login session is rejected after this time.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlCredential)
 */
@ExperimentalKtorApi
@Serializable
public class SamlCredential internal constructor(
    public val nameId: String,
    public val sessionIndex: String?,
    public val issuer: String?,
    public val attributes: Map<String, List<String>>,
    public val sessionExpiresAt: Instant? = null,
    public val nameIdFormat: NameIdFormat? = null,
    public val nameQualifier: String? = null,
    public val spNameQualifier: String? = null,
) {
    /**
     * Returns the first value of the attribute named [name], or `null` if it is not present.
     */
    public fun getAttribute(name: String): String? = attributes[name]?.firstOrNull()

    /**
     * Returns all values of the attribute named [name], or an empty list if it is not present.
     */
    public fun getAttributeValues(name: String): List<String> = attributes[name] ?: emptyList()

    /**
     * Returns `true` if the assertion contains an attribute named [name].
     */
    public fun hasAttribute(name: String): Boolean = attributes.containsKey(name)

    internal fun isExpired(clock: Clock = Clock.System): Boolean =
        sessionExpiresAt?.let { it <= clock.now() } ?: false

    internal companion object {
        fun from(assertion: Assertion): SamlCredential {
            val nameId = samlRequire(assertion.subject?.nameID) { "SAML assertion must contain a NameID" }
            val nameIdValue = samlRequire(nameId.value) { "SAML assertion must contain a NameID" }
            return SamlCredential(
                nameId = nameIdValue,
                sessionIndex = assertion.authnStatements.firstOrNull()?.sessionIndex,
                issuer = assertion.issuer?.value,
                attributes = assertion.buildAttributesMap(),
                sessionExpiresAt = assertion.authnStatements.firstOrNull()?.sessionNotOnOrAfter?.toKotlinInstant(),
                nameIdFormat = nameId.format?.let(::NameIdFormat),
                nameQualifier = nameId.nameQualifier,
                spNameQualifier = nameId.spNameQualifier,
            )
        }
    }
}

private fun Assertion.buildAttributesMap(): Map<String, List<String>> = buildMap {
    attributeStatements.forEach { attributeStatement ->
        attributeStatement.attributes.forEach { attribute ->
            val name = attribute.name ?: return@forEach
            val values = attribute.attributeValues.mapNotNull { attributeValue ->
                (attributeValue as? XSString)?.value ?: attributeValue.dom?.textContent
            }
            if (values.isNotEmpty()) {
                put(name, this[name].orEmpty() + values)
            }
        }
    }
}
