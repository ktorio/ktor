/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml.protocol

import net.shibboleth.shared.xml.ParserPool
import net.shibboleth.shared.xml.impl.BasicParserPool
import org.opensaml.core.config.InitializationService
import org.opensaml.core.xml.XMLObjectBuilderFactory
import org.opensaml.core.xml.config.XMLObjectProviderRegistrySupport
import org.opensaml.core.xml.io.MarshallerFactory
import org.opensaml.core.xml.io.UnmarshallerFactory
import javax.xml.XMLConstants

/**
 * Initializes the OpenSAML library once and gives access to its registries and its secure XML parser pool.
 */
internal object LibSaml {
    const val DEFAULT_MAX_XML_DEPTH: Int = 50
    const val DEFAULT_MAX_XML_ATTRIBUTES: Int = 100

    private val initialization: Unit by lazy { InitializationService.initialize() }

    val parserPool: ParserPool by lazy {
        createParserPool(DEFAULT_MAX_XML_DEPTH, DEFAULT_MAX_XML_ATTRIBUTES)
    }

    fun createParserPool(maxDepth: Int, maxAttributes: Int): ParserPool {
        ensureInitialized()
        return createSecureParserPool(maxDepth, maxAttributes)
    }

    val builderFactory: XMLObjectBuilderFactory
        get() {
            ensureInitialized()
            return XMLObjectProviderRegistrySupport.getBuilderFactory()
        }

    val marshallerFactory: MarshallerFactory
        get() {
            ensureInitialized()
            return XMLObjectProviderRegistrySupport.getMarshallerFactory()
        }

    val unmarshallerFactory: UnmarshallerFactory
        get() {
            ensureInitialized()
            return XMLObjectProviderRegistrySupport.getUnmarshallerFactory()
        }

    fun ensureInitialized() = initialization

    private fun createSecureParserPool(maxDepth: Int, maxAttributes: Int): BasicParserPool = BasicParserPool().apply {
        maxPoolSize = 50
        isCoalescing = true
        isIgnoreComments = true
        isNamespaceAware = true
        isIgnoreElementContentWhitespace = true

        setBuilderFeatures(
            mapOf(
                "http://apache.org/xml/features/disallow-doctype-decl" to true,
                "http://xml.org/sax/features/external-general-entities" to false,
                "http://xml.org/sax/features/external-parameter-entities" to false,
                "http://apache.org/xml/features/nonvalidating/load-external-dtd" to false,
                // Limits entity expansion
                XMLConstants.FEATURE_SECURE_PROCESSING to true
            )
        )

        // No access to external DTDs and schemas, and limits on the shape of the document
        setBuilderAttributes(
            mapOf(
                XMLConstants.ACCESS_EXTERNAL_DTD to "",
                XMLConstants.ACCESS_EXTERNAL_SCHEMA to "",
                "jdk.xml.maxElementDepth" to maxDepth.toString(),
                "jdk.xml.elementAttributeLimit" to maxAttributes.toString(),
            )
        )

        initialize()
    }
}
