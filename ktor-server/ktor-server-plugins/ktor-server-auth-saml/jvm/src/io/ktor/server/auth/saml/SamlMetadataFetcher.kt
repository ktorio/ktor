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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.Logger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Exception thrown when IdP metadata fetch or parsing fails during registration or refresh.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlMetadataFetchException)
 */
@ExperimentalKtorApi
public class SamlMetadataFetchException internal constructor(message: String, cause: Throwable) :
    Exception(message, cause)

/**
 * Fetches IdP metadata XML from [url] and parses it into [SamlIdentityProviderMetadata].
 *
 * @throws SamlMetadataFetchException when the metadata cannot be fetched.
 * @throws SamlInvalidMetadataException when the fetched document is not valid metadata.
 */
internal suspend fun HttpClient.fetchSamlIdentityProviderMetadata(url: String): SamlIdentityProviderMetadata {
    val xml = try {
        get(url) {
            expectSuccess = true
        }.bodyAsText()
    } catch (cause: Exception) {
        currentCoroutineContext().ensureActive()
        throw SamlMetadataFetchException("Failed to fetch SAML identity provider metadata from $url", cause)
    }
    return parseSamlIdentityProviderMetadata(xml)
}

/**
 * Fetches IdP metadata from [url], trying up to [maxAttempts] times with [retryDelay] between the attempts.
 *
 * @throws SamlMetadataFetchException when the last attempt cannot fetch the metadata.
 * @throws SamlInvalidMetadataException when the document of the last attempt is not valid metadata.
 */
internal suspend fun HttpClient.fetchSamlIdentityProviderMetadata(
    url: String,
    maxAttempts: Int,
    retryDelay: Duration,
    onRetry: (nextAttempt: Int, cause: Exception) -> Unit,
): SamlIdentityProviderMetadata {
    var attempt = 1
    while (true) {
        val failure = try {
            return fetchSamlIdentityProviderMetadata(url)
        } catch (cause: SamlMetadataFetchException) {
            cause
        } catch (cause: SamlInvalidMetadataException) {
            cause
        }
        currentCoroutineContext().ensureActive()
        if (attempt >= maxAttempts) throw failure
        attempt++
        onRetry(attempt, failure)
        delay(retryDelay)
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
        if (newMetadata.entityId != trustedMetadata.current.entityId) {
            throw SamlInvalidMetadataException(
                "The entity ID in the refreshed metadata differs from the entity ID of the registered identity provider"
            )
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
            refreshWithinTimeout()
        }
    }

    private suspend fun refreshWithinTimeout(): Boolean {
        val refreshed = try {
            withTimeoutOrNull(SignatureFailureRefreshTimeout) { refresh() }
        } catch (cause: Exception) {
            currentCoroutineContext().ensureActive()
            logger.warn("SAML metadata refresh after a failed signature did not succeed: ${cause.message}")
            return false
        }
        if (refreshed == null) {
            logger.warn("SAML metadata refresh after a failed signature timed out")
            return false
        }
        logger.info("Refreshed SAML identity provider metadata after a signature failed verification")
        return true
    }
}
