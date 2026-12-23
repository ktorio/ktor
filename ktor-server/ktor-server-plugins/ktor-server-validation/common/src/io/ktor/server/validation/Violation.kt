/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.validation

import io.ktor.server.plugins.*
import io.ktor.utils.io.*

/**
 * Where a request parameter lives.
 */
@ExperimentalKtorApi
public enum class ParameterLocation { Query, Path, Header, Cookie, Form }

/**
 * Describes the place in a request where a [Violation] was found.
 */
@ExperimentalKtorApi
public sealed interface ViolationLocation {
    /**
     * A place in the request body, given as a JSON pointer such as `#/address/city`.
     */
    public class Body(public val pointer: String) : ViolationLocation {
        override fun toString(): String = pointer
    }

    /**
     * A request parameter called [name] found in [location].
     */
    public class Parameter(public val name: String, public val location: ParameterLocation) : ViolationLocation {
        override fun toString(): String = "$location parameter $name"
    }
}

/**
 * A single failed check.
 *
 * @property location where the problem was found, or `null` when the check names no property
 * @property message describes the problem
 * @property code an optional machine-readable code for the problem
 */
@ExperimentalKtorApi
public class Violation(
    public val location: ViolationLocation?,
    public val message: String,
    public val code: String? = null,
) {
    override fun toString(): String = if (location == null) message else "$location: $message"
}

/**
 * Every [violations] found when a validator ran.
 */
@ExperimentalKtorApi
public class ValidationFailed(public val violations: List<Violation>)

/**
 * Thrown when validation fails. It is a [BadRequestException], so it is answered with 400 unless handled.
 */
@ExperimentalKtorApi
public class ValidationException(public val error: ValidationFailed) : BadRequestException(
    "Validation failed: " + error.violations.joinToString("; ")
)
