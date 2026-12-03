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
 *
 * @param onRetry called before each retry with the number of the next attempt and the failure of the last one.
 * @throws SamlMetadataFetchException when the last attempt fails.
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
                throw SamlMetadataFetchException(
                    "Failed to fetch SAML IdP metadata after $maxAttempts attempt(s)",
                    cause
                )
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
 * Anyone can send a message with a bad signature, so this bounds the requests they can cause.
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

    /**
     * Fetches the metadata and starts using it.
     *
     * @throws SamlMetadataFetchException when the metadata cannot be fetched or parsed, or names another entity ID.
     */
    suspend fun refresh() {
        val newMetadata = client.fetchSamlIdentityProviderMetadata(metadataUrl)
        val entityId = trustedMetadata.current.entityId
        if (newMetadata.entityId != entityId) {
            throw SamlMetadataFetchException(
                "The entity ID in the refreshed metadata changed from $entityId to ${newMetadata.entityId}"
            )
        }
        trustedMetadata.update(newMetadata)
    }

    /**
     * Refreshes the metadata after a signature failed with [failedVerifier], unless such a refresh was already
     * attempted within [signatureFailureRefreshInterval]. Requests that fail at the same time share one refresh.
     *
     * @return `true` when the metadata was refreshed since [failedVerifier] was created.
     */
    suspend fun refreshAfterSignatureFailure(failedVerifier: SamlSignatureVerifier): Boolean {
        if (!signatureFailureRefreshInterval.isPositive()) return false
        return signatureFailureMutex.withLock {
            if (trustedMetadata.signatureVerifier !== failedVerifier) return true
            val lastRefresh = lastSignatureFailureRefresh
            if (lastRefresh != null && lastRefresh.elapsedNow() < signatureFailureRefreshInterval) return false
            // A failed attempt counts too, so an unavailable metadata URL is not requested for every message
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
