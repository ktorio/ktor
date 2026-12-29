/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml

import io.ktor.utils.io.*
import org.opensaml.security.x509.BasicX509Credential
import java.io.File
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.PrivateKey
import java.security.cert.X509Certificate

/**
 * An X.509 signing/encryption credential (certificate and private key) used by the Service Provider.
 *
 * Create instances with [SamlKey.fromKeyStore] and assign them to
 * [SamlServiceProviderMetadata.signingCredential] or [SamlServiceProviderMetadata.encryptionCredential].
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlKey)
 */
@ExperimentalKtorApi
public class SamlKey internal constructor(internal val credential: BasicX509Credential) {
    public companion object {
        /**
         * Loads a credential (certificate and private key) from a KeyStore file. The file is read on the calling
         * thread. The credential is loaded once and can be reused for several identity providers.
         *
         * ```kotlin
         * install(Saml) {
         *     serviceProvider {
         *         signingCredential = SamlKey.fromKeyStore(
         *             keystorePath = "/path/to/keystore.jks",
         *             keystorePassword = "password",
         *             keyAlias = "sp-key",
         *             keyPassword = "password",
         *         )
         *     }
         * }
         * ```
         *
         * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlKey.Companion.fromKeyStore)
         *
         * @param keystorePath Path to the KeyStore file
         * @param keystorePassword Password for the KeyStore
         * @param keyAlias Alias of the private key in the KeyStore
         * @param keyPassword Password for the private key
         * @param keystoreType KeyStore type (JKS, PKCS12, etc.). Default: JKS
         * @return A [SamlKey] containing the private key and certificate
         * @throws java.io.IOException when the file cannot be read, is not a KeyStore of [keystoreType], or
         * [keystorePassword] is wrong.
         * @throws java.security.GeneralSecurityException when [keystoreType] is not supported, [keyPassword] is
         * wrong, or the alias has no private key with an X.509 certificate.
         */
        public fun fromKeyStore(
            keystorePath: String,
            keystorePassword: String,
            keyAlias: String,
            keyPassword: String,
            keystoreType: String = "JKS"
        ): SamlKey {
            val keyStore = loadKeyStore(keystorePath, keystorePassword, keystoreType)
            val key = keyStore.getKey(keyAlias, keyPassword.toCharArray()) as? PrivateKey
                ?: throw KeyStoreException("Key with alias '$keyAlias' not found or is not a PrivateKey")
            val certificateChain = keyStore.getCertificateChain(keyAlias)
                ?: throw KeyStoreException("Certificate chain for alias '$keyAlias' not found")
            val certificate = certificateChain.firstOrNull() as? X509Certificate
                ?: throw KeyStoreException("First certificate in chain is not an X509Certificate")
            return SamlKey(BasicX509Credential(certificate).also { it.setPrivateKey(key) })
        }
    }
}

private fun loadKeyStore(path: String, password: String, type: String): KeyStore {
    return KeyStore.getInstance(type).apply {
        File(path).inputStream().use { fis ->
            load(fis, password.toCharArray())
        }
    }
}

/**
 * Checks if the given credential's private key can be used for SAML assertion decryption.
 */
internal val BasicX509Credential.supportsDecryption
    get(): Boolean {
        val keyAlgorithm = privateKey?.algorithm ?: return false
        return keyAlgorithm.equals("RSA", ignoreCase = true)
    }
