/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.validation

import io.ktor.utils.io.*
import kotlin.reflect.KProperty

/**
 * A value produced by a part of a validator that may have failed.
 * Read it with `by` and use it only inside [ValidationScope.build], where every part is known to be present.
 */
@ExperimentalKtorApi
public class Parsed<T> internal constructor(private val value: Any?, private val present: Boolean) {
    /**
     * @throws IllegalStateException when the part failed, or when read outside [ValidationScope.build].
     */
    public operator fun getValue(thisRef: Any?, property: KProperty<*>): T {
        check(present) { "'${property.name}' failed validation, so it can only be read inside build { }" }
        @Suppress("UNCHECKED_CAST")
        return value as T
    }
}

/**
 * The receiver of a validator lambda. Checks only record violations, so one run reports every problem.
 */
@KtorDsl
@ExperimentalKtorApi
public class ValidationScope internal constructor(
    private val prefix: String = "",
    private val violations: MutableList<Violation> = mutableListOf(),
) {
    /**
     * Records a violation named by [message] when [condition] is false.
     * [at] names the property that was checked.
     */
    public fun ensure(condition: Boolean, at: String? = null, code: String? = null, message: () -> String) {
        if (!condition) violation(at, code, message)
    }

    /**
     * Records a violation unconditionally. It is the same as `ensure(false)`.
     */
    public fun violation(at: String? = null, code: String? = null, message: () -> String) {
        val pointer = prefix + if (at != null) "/" + escapePointer(at) else ""
        val location = if (pointer.isEmpty()) null else ViolationLocation.Body("#$pointer")
        violations += Violation(location, message(), code)
    }

    /**
     * Runs [parse], which returns `null` for a bad value, and records a violation named by [message] in that case.
     */
    public suspend fun <T : Any> field(
        at: String,
        code: String? = null,
        message: () -> String,
        parse: suspend () -> T?,
    ): Parsed<T> {
        val value = parse()
        if (value == null) {
            violation(at, code, message)
            return Parsed(null, present = false)
        }
        return Parsed(value, present = true)
    }

    /**
     * Runs [validator] on [value]. Its violations are reported under the name [at].
     */
    public suspend fun <I, O> nested(value: I, validator: ParsingValidator<I, O>, at: String): Parsed<O> {
        val nestedPrefix = prefix + "/" + escapePointer(at)
        return try {
            Parsed(validator.validate(value), present = true)
        } catch (cause: ValidationException) {
            cause.error.violations.mapTo(violations) { it.under(nestedPrefix) }
            Parsed(null, present = false)
        }
    }

    /**
     * Runs [check] on every element of [values]. An element is reported as `at/index`.
     */
    public suspend fun <T> each(values: Iterable<T>, at: String, check: suspend ValidationScope.(T) -> Unit) {
        val elementPrefix = prefix + "/" + escapePointer(at)
        values.forEachIndexed { index, element ->
            ValidationScope("$elementPrefix/$index", violations).check(element)
        }
    }

    /**
     * Runs [block] and returns its result if no violation was recorded.
     *
     * @throws ValidationException when a violation was recorded
     */
    public suspend fun <O> build(block: suspend () -> O): O {
        if (violations.isNotEmpty()) invalid()
        return block()
    }

    /**
     * Stops the validator now.
     *
     * @throws ValidationException always, with the violations recorded so far
     */
    public fun invalid(): Nothing = throw ValidationException(ValidationFailed(violations.toList()))
}

private fun escapePointer(segment: String): String = segment.replace("~", "~0").replace("/", "~1")

private fun Violation.under(prefix: String): Violation {
    val relative = when (val location = location) {
        null -> ""
        is ViolationLocation.Body -> location.pointer.removePrefix("#")
        is ViolationLocation.Parameter -> return this
    }
    return Violation(ViolationLocation.Body("#$prefix$relative"), message, code)
}
