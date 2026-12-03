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
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import javax.xml.XMLConstants

/**
 * Initializes the OpenSAML library once and gives access to its registries and its secure XML parser pool.
 */
internal object LibSaml {
    private val logger: Logger = LoggerFactory.getLogger(LibSaml::class.java)

    /** XML parser pool with XXE protection. Its first use initializes OpenSAML; a failed attempt is repeated. */
    val parserPool: ParserPool by lazy {
        try {
            logger.info("Initializing OpenSAML library...")
            InitializationService.initialize()
            createSecureParserPool().also { logger.info("OpenSAML library initialized successfully") }
        } catch (e: Exception) {
            logger.error("Failed to initialize OpenSAML library", e)
            throw InitializationException("OpenSAML initialization failed", e)
        }
    }

    /*
     * The OpenSAML registries are available only after initialization, so they are read through these accessors.
     */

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

    /** Initializes OpenSAML once. Thread-safe and idempotent. */
    fun ensureInitialized() {
        parserPool
    }

    /** Creates a parser pool that rejects DOCTYPE declarations, external entities, and external DTDs. */
    private fun createSecureParserPool(): BasicParserPool = BasicParserPool().apply {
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

        // No access to external DTDs and schemas
        setBuilderAttributes(
            mapOf(
                XMLConstants.ACCESS_EXTERNAL_DTD to "",
                XMLConstants.ACCESS_EXTERNAL_SCHEMA to ""
            )
        )

        initialize()
    }

    class InitializationException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
}
