/*
 * Copyright 2014-2025 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.sessions.*
import io.ktor.utils.io.*
import kotlin.reflect.*

/**
 * A session-based [Authentication] provider.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.SessionAuthenticationProvider)
 *
 * @see [session]
 *
 * @property type of session
 * @property challengeFunction to be used if there is no session
 * @property validator applied to an application call and session providing an authenticated principal or null
 * if credentials are invalid
 */
public class SessionAuthenticationProvider<T : Any> private constructor(
    config: Config<T>
) : AuthenticationProvider(config) {
    public val type: KClass<T> = config.type

    /**
     * The name of the session this provider authenticates, or `null` when the session is resolved by its [type].
     */
    @InternalAPI
    public val sessionName: String? = config.sessionName

    private val challengeFunction: SessionAuthChallengeFunction<T> = config.challengeFunction

    private val validator: AuthenticationFunction<T> = config.validator

    @OptIn(InternalAPI::class)
    override suspend fun onAuthenticate(context: AuthenticationContext) {
        val call = context.call
        val session = if (sessionName == null) {
            call.sessions.get(type)
        } else {
            call.sessions.getSessionByName(sessionName)
        }
        val principal = session?.let { validator(call, it) }

        if (principal != null) {
            context.principal(name, principal)
        } else {
            val cause =
                if (session == null) {
                    AuthenticationFailedCause.NoCredentials
                } else {
                    AuthenticationFailedCause.InvalidCredentials
                }

            @Suppress("NAME_SHADOWING")
            context.challenge(SessionAuthChallengeKey, cause) { challenge, call ->
                challengeFunction(SessionChallengeContext(call), principal)
                if (!challenge.completed && call.response.status() != null) {
                    challenge.complete()
                }
            }
        }
    }

    private fun CurrentSession.getSessionByName(sessionName: String): T? {
        val session = get(sessionName) ?: return null
        check(type.isInstance(session)) {
            "Session provider `$sessionName` returned an instance of `${session::class}`, but `$type` was expected."
        }
        @Suppress("UNCHECKED_CAST")
        return session as T
    }

    /**
     * A configuration for the [session] authentication provider.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.SessionAuthenticationProvider.Config)
     */
    public class Config<T : Any> @PublishedApi internal constructor(
        name: String?,
        description: String?,
        internal val type: KClass<T>
    ) : AuthenticationProvider.Config(name, description) {
        internal var sessionName: String? = null

        internal var validator: AuthenticationFunction<T> = UninitializedValidator

        internal var challengeFunction: SessionAuthChallengeFunction<T> = { call.respond(UnauthorizedResponse()) }

        /**
         * Specifies a response to send back if authentication failed.
         *
         * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.SessionAuthenticationProvider.Config.challenge)
         */
        public fun challenge(block: SessionAuthChallengeFunction<T>) {
            challengeFunction = block
        }

        /**
         * Specifies a response to send back if authentication failed.
         *
         * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.SessionAuthenticationProvider.Config.challenge)
         */
        public fun challenge(redirectUrl: String) {
            challenge {
                call.respondRedirect(redirectUrl)
            }
        }

        /**
         * Specifies a response to send back if authentication failed.
         *
         * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.SessionAuthenticationProvider.Config.challenge)
         */
        public fun challenge(redirect: Url) {
            challenge(redirect.toString())
        }

        /**
         * Sets a validation function that checks a given [T] session instance and returns principal [Any],
         * or null if the session does not correspond to an authenticated principal.
         *
         * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.SessionAuthenticationProvider.Config.validate)
         */
        public fun validate(block: suspend ApplicationCall.(T) -> Any?) {
            check(validator === UninitializedValidator) { "Only one validator could be registered" }
            validator = block
        }

        private fun verifyConfiguration() {
            check(validator !== UninitializedValidator) {
                "It should be a validator supplied to a session auth provider"
            }
        }

        @PublishedApi
        internal fun buildProvider(): SessionAuthenticationProvider<T> {
            verifyConfiguration()
            return SessionAuthenticationProvider(this)
        }
    }

    public companion object {
        private val UninitializedValidator: suspend ApplicationCall.(Any) -> Any? = {
            error("It should be a validator supplied to a session auth provider")
        }
    }
}

/**
 * Installs the session [Authentication] provider.
 * This provider provides the ability to authenticate a user that already has an associated session.
 *
 * To learn how to configure the session provider, see [Session authentication](https://ktor.io/docs/session-auth.html).
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.session)
 */
public inline fun <reified T : Any> AuthenticationConfig.session(
    name: String? = null
) {
    session(name, T::class)
}

/**
 * Installs the session [Authentication] provider.
 * This provider provides the ability to authenticate a user that already has an associated session.
 *
 * To learn how to configure the session provider, see [Session authentication](https://ktor.io/docs/session-auth.html).
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.session)
 */
public fun <T : Any> AuthenticationConfig.session(
    name: String? = null,
    kClass: KClass<T>
) {
    session(name, kClass) {
        validate { session -> session }
    }
}

/**
 * Installs the session [Authentication] provider.
 * This provider provides the ability to authenticate a user that already has an associated session.
 *
 * To learn how to configure the session provider, see [Session authentication](https://ktor.io/docs/session-auth.html).
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.session)
 */
public inline fun <reified T : Any> AuthenticationConfig.session(
    name: String? = null,
    noinline configure: SessionAuthenticationProvider.Config<T>.() -> Unit
) {
    session(name, T::class, configure)
}

/**
 * Installs the session [Authentication] provider.
 * This provider provides the ability to authenticate a user that already has an associated session.
 *
 * To learn how to configure the session provider, see [Session authentication](https://ktor.io/docs/session-auth.html).
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.session)
 */
public fun <T : Any> AuthenticationConfig.session(
    name: String?,
    kClass: KClass<T>,
    configure: SessionAuthenticationProvider.Config<T>.() -> Unit,
) {
    session(name, description = null, kClass, configure)
}

/**
 * Installs the session [Authentication] provider with description.
 * This provider provides the ability to authenticate a user that already has an associated session.
 *
 * To learn how to configure the session provider, see [Session authentication](https://ktor.io/docs/session-auth.html).
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.session)
 */
public inline fun <T : Any> AuthenticationConfig.session(
    name: String?,
    description: String?,
    kClass: KClass<T>,
    configure: SessionAuthenticationProvider.Config<T>.() -> Unit,
) {
    val provider = SessionAuthenticationProvider.Config(name, description, kClass).apply(configure).buildProvider()
    register(provider)
}

/**
 * A context for [SessionAuthChallengeFunction].
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.SessionChallengeContext)
 */
public class SessionChallengeContext(
    public val call: ApplicationCall
)

/**
 * Specifies what to send back if session authentication fails.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.SessionAuthChallengeFunction)
 */
public typealias SessionAuthChallengeFunction<T> = suspend SessionChallengeContext.(T?) -> Unit

/**
 * A key used to register authentication challenge.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.SessionAuthChallengeKey)
 */
public const val SessionAuthChallengeKey: String = "SessionAuth"
