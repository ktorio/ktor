/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.validation

import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.utils.io.*
import kotlin.jvm.JvmName

/**
 * Checks a value of type [I] and returns the checked value of type [O].
 */
@ExperimentalKtorApi
public fun interface ParsingValidator<I, O> {
    /**
     * @return the checked value
     * @throws ValidationException with every violation when the value is not valid
     */
    public suspend fun validate(value: I): O
}

/**
 * A [ParsingValidator] that returns the value it was given.
 */
public typealias Validator<T> = ParsingValidator<T, T>

/**
 * Creates a validator whose [check] only records violations. A valid value is returned as it is.
 */
@ExperimentalKtorApi
public fun <T> validator(check: suspend ValidationScope.(T) -> Unit): Validator<T> = Validator { value ->
    val scope = ValidationScope()
    scope.check(value)
    scope.build { value }
}

/**
 * Creates a validator whose [parse] records violations and returns the checked value, usually from
 * [ValidationScope.build].
 */
@ExperimentalKtorApi
@JvmName("parsingValidator")
public fun <I, O> validator(parse: suspend ValidationScope.(I) -> O): ParsingValidator<I, O> =
    ParsingValidator { value -> ValidationScope().parse(value) }

/**
 * Receives the request body as [I] and checks it with [validator].
 *
 * @return the checked value
 * @throws ValidationException when the body is not valid
 */
@ExperimentalKtorApi
public suspend inline fun <reified I, O> ApplicationCall.receive(validator: ParsingValidator<I, O>): O =
    validator.validate(receive<I>())
