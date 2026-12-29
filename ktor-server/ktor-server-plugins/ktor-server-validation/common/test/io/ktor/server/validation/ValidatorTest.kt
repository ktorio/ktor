/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.validation

import kotlinx.coroutines.test.runTest
import kotlin.test.*

class ValidatorTest {
    private class Address(val city: String)
    private class User(val name: String, val email: String, val address: Address, val tags: List<String>)

    private val addressValidator = validator<Address> { address ->
        ensure(address.city.isNotBlank(), at = "city") { "must not be blank" }
    }

    private val userValidator = validator<User> { user ->
        ensure(user.name.isNotBlank(), at = "name", code = "user.name.blank") { "must not be blank" }
        if (user.email.isBlank()) {
            violation(at = "email") { "must not be blank" }
            return@validator
        }
        ensure('@' in user.email, at = "email") { "invalid format" }
        nested(user.address, addressValidator, at = "address")
        each(user.tags, at = "tags") { tag -> ensure(tag.length <= 3) { "too long" } }
    }

    private suspend fun violationsOf(user: User): List<Violation> =
        assertFailsWith<ValidationException> { userValidator.validate(user) }.error.violations

    private fun List<Violation>.pointers() = map { (it.location as ViolationLocation.Body).pointer }

    @Test
    fun `valid value is returned as it is`() = runTest {
        val user = User("bob", "bob@example.com", Address("Berlin"), listOf("a"))
        assertSame(user, userValidator.validate(user))
    }

    @Test
    fun `every violation is reported with its pointer`() = runTest {
        val violations = violationsOf(User("", "bob", Address(" "), listOf("ok", "long-tag", "x")))

        assertEquals(listOf("#/name", "#/email", "#/address/city", "#/tags/1"), violations.pointers())
        assertEquals("user.name.blank", violations.first().code)
        assertEquals("invalid format", violations[1].message)
    }

    @Test
    fun `early return stops later checks`() = runTest {
        val violations = violationsOf(User("bob", "", Address(""), emptyList()))
        assertEquals(listOf("#/email"), violations.pointers())
    }

    @Test
    fun `violation without a name has no location`() = runTest {
        val validator = validator<String> { ensure(it.isNotEmpty()) { "empty" } }
        val violation = assertFailsWith<ValidationException> { validator.validate("") }.error.violations.single()
        assertNull(violation.location)
    }

    @Test
    fun `pointer segments are escaped`() = runTest {
        val validator = validator<String> { violation(at = "a/b~c") { "bad" } }
        val failed = assertFailsWith<ValidationException> { validator.validate("") }
        assertEquals(listOf("#/a~1b~0c"), failed.error.violations.pointers())
    }

    @Test
    fun `exception message lists violations`() = runTest {
        val failed =
            assertFailsWith<ValidationException> { userValidator.validate(User("", "", Address("x"), emptyList())) }
        assertEquals("Validation failed: #/name: must not be blank; #/email: must not be blank", failed.message)
    }

    private class SignUpRequest(val name: String, val email: String, val address: Address)
    private class SignUp(val name: String, val email: String, val city: String)

    private val addressParser = validator<Address, String> { address ->
        ensure(address.city.isNotBlank(), at = "city") { "must not be blank" }
        build { address.city.trim() }
    }

    private val signUpValidator = validator<SignUpRequest, SignUp> { request ->
        ensure(request.name.isNotBlank(), at = "name") { "must not be blank" }
        val email by field(at = "email", message = { "not an email address" }) {
            request.email.takeIf { '@' in it }?.lowercase()
        }
        val city by nested(request.address, addressParser, at = "address")
        build { SignUp(request.name.trim(), email, city) }
    }

    @Test
    fun `validator can return a different type`() = runTest {
        val signUp = signUpValidator.validate(SignUpRequest(" bob ", "Bob@Example.com", Address(" Kyiv ")))
        assertEquals("bob", signUp.name)
        assertEquals("bob@example.com", signUp.email)
        assertEquals("Kyiv", signUp.city)
    }

    @Test
    fun `parts that failed are reported and build does not run`() = runTest {
        val failed = assertFailsWith<ValidationException> {
            signUpValidator.validate(SignUpRequest("", "bob", Address("")))
        }
        assertEquals(listOf("#/name", "#/email", "#/address/city"), failed.error.violations.pointers())
    }

    @Test
    fun `invalid stops a parsing validator with recorded violations`() = runTest {
        val validator = validator<String, Int> { value ->
            if (value.isBlank()) {
                violation(at = "value") { "must not be blank" }
                invalid()
            }
            build { value.length }
        }
        assertEquals(3, validator.validate("abc"))
        assertEquals(1, assertFailsWith<ValidationException> { validator.validate("") }.error.violations.size)
    }

    @Test
    fun `parsed value read outside build throws`() = runTest {
        val validator = validator<String, Int> { value ->
            val number by field(at = "n", message = { "not a number" }) { value.toIntOrNull() }
            number
        }
        assertFailsWith<IllegalStateException> { validator.validate("x") }
    }
}
