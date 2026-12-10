/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml

import io.ktor.client.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.server.auth.saml.protocol.*
import io.ktor.utils.io.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.slf4j.Logger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Exception thrown when IdP metadata fetch or parsing fails during registration or refresh.
 */
@ExperimentalKtorApi
public class SamlMetadataFetchException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Fetches IdP metadata XML from [url] and parses it into [SamlIdentityProviderMetadata].
 *
 * @throws SamlMetadataFetchException when the metadata cannot be fetched or parsed.
 */
internal suspend fun HttpClient.fetchSamlIdentityProviderMetadata(url: String): SamlIdentityProviderMetadata {
    val xml = try {
        get(url) {
            expectSuccess = true
        }.bodyAsText()
    } catch (cause: CancellationException) {
        throw cause
    } catch (cause: Exception) {
        throw SamlMetadataFetchException("Failed to fetch SAML IdP metadata from $url", cause)
    }
    return try {
        parseSamlIdentityProviderMetadata(xml)
    } catch (cause: Exception) {
        throw SamlMetadataFetchException("Failed to parse SAML IdP metadata from $url", cause)
    }
}

/**
 * Fetches IdP metadata from [url], trying up to [maxAttempts] times with [retryDelay] between the attempts.
 */
internal suspend fun HttpClient.fetchSamlIdentityProviderMetadata(
    url: String,
    maxAttempts: Int,
    retryDelay: Duration,
    onRetry: (nextAttempt: Int, cause: SamlMetadataFetchException) -> Unit,
): SamlIdentityProviderMetadata {
    var attempt = 1
    while (true) {
        try {
            return fetchSamlIdentityProviderMetadata(url)
        } catch (cause: SamlMetadataFetchException) {
            if (attempt >= maxAttempts) {
                val message = "Failed to fetch SAML IdP metadata after $maxAttempts attempt(s)"
                throw SamlMetadataFetchException(message, cause)
            }
            attempt++
            onRetry(attempt, cause)
            delay(retryDelay)
        }
    }
}

private val SignatureFailureRefreshTimeout = 10.seconds

/**
 * Refreshes [trustedMetadata] from [metadataUrl].
 *
 * @param signatureFailureRefreshInterval the minimum time between refreshes started by failed signatures.
 */
internal class SamlMetadataRefresher(
    private val client: HttpClient,
    private val metadataUrl: String,
    private val trustedMetadata: SamlTrustedMetadata,
    private val signatureFailureRefreshInterval: Duration,
    private val logger: Logger,
) {
    private val signatureFailureMutex = Mutex()
    private var lastSignatureFailureRefresh: TimeMark? = null

    suspend fun refresh() {
        val newMetadata = client.fetchSamlIdentityProviderMetadata(metadataUrl)
        val entityId = trustedMetadata.current.entityId
        if (newMetadata.entityId != entityId) {
            val message = "The entity ID in the refreshed metadata changed from $entityId to ${newMetadata.entityId}"
            throw SamlMetadataFetchException(message)
        }
        trustedMetadata.update(newMetadata)
    }

    /**
     * Refreshes the metadata after a signature failed with [verifier], unless such a refresh was already
     * attempted within [signatureFailureRefreshInterval].
     *
     * @return `true` when the metadata was refreshed since [verifier] was created.
     */
    suspend fun refreshAfterSignatureFailure(verifier: SamlSignatureVerifier): Boolean {
        if (!signatureFailureRefreshInterval.isPositive()) {
            return false
        }
        return signatureFailureMutex.withLock {
            if (trustedMetadata.signatureVerifier !== verifier) return true
            val lastRefresh = lastSignatureFailureRefresh
            if (lastRefresh != null && lastRefresh.elapsedNow() < signatureFailureRefreshInterval) {
                return false
            }
            lastSignatureFailureRefresh = TimeSource.Monotonic.markNow()
            try {
                withTimeout(SignatureFailureRefreshTimeout) { refresh() }
                logger.info("Refreshed SAML identity provider metadata after a signature failed verification")
                true
            } catch (cause: SamlMetadataFetchException) {
                logger.warn("SAML metadata refresh after a failed signature did not succeed: ${cause.message}")
                false
            } catch (_: TimeoutCancellationException) {
                logger.warn("SAML metadata refresh after a failed signature timed out")
                false
            }
        }
    }
}
