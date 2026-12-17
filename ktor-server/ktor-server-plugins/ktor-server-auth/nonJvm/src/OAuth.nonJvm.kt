/*
 * Copyright 2014-2023 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth

context(context: AuthenticationContext, settings: OAuthServerSettings.OAuth1aServerSettings)
internal actual suspend fun OAuthAuthenticationProvider.authenticateOAuth1a() {
    error("OAuth1a settings '${settings.name}' are supported only on the JVM")
}
