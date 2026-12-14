/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.tests.http

import io.ktor.http.*
import io.ktor.utils.io.InternalAPI
import kotlin.test.*

/**
 * Query string parsing tests shared by all [Parameters] implementations that parse a raw query string.
 */
abstract class QueryParametersTestBase {

    /**
     * Parses [query] starting at [startIndex] (a [limit] of `null` means "no limit").
     */
    protected abstract fun parse(
        query: String,
        startIndex: Int = 0,
        limit: Int? = null,
        decode: Boolean = true
    ): Parameters

    protected fun assertQuery(
        query: String,
        startIndex: Int = 0,
        limit: Int? = null,
        decode: Boolean = true,
        builder: ParametersBuilder.() -> Unit
    ) {
        val parameters = parse(query, startIndex, limit, decode)
        val built = Parameters.build(builder)
        assertEquals(built.names(), parameters.names())
        assertEquals(built.isEmpty(), parameters.isEmpty())
        for (name in built.names()) {
            assertEquals(built.getAll(name), parameters.getAll(name), "values of $name")
        }
        assertEquals(
            built.entries().associate { it.key to it.value },
            parameters.entries().associate {
                it.key to
                    it.value
            }
        )
    }

    @Test
    fun oauthTest() {
        assertQuery("redirected=true&oauth_token=token1&oauth_verifier=verifier1") {
            append("redirected", "true")
            append("oauth_token", "token1")
            append("oauth_verifier", "verifier1")
        }
    }

    @Test
    fun emptyTest() {
        assertQuery("") {}
        assertQuery("   ") {}
    }

    @Test
    fun escapePlusTest() {
        assertQuery("id=1&optional=ok%2B.plus") {
            append("id", "1")
            append("optional", "ok+.plus")
        }
    }

    @Test
    fun escapeSpaceTest() {
        assertQuery("id=1&optional=ok%20space") {
            append("id", "1")
            append("optional", "ok space")
        }
        assertQuery("id=1&optional=ok%20") {
            append("id", "1")
            append("optional", "ok ")
        }
    }

    @Test
    fun skipSpaces() {
        assertQuery(" id=1 & optional= ok%20space") {
            append("id", "1")
            append("optional", "ok space")
        }
    }

    @Test
    fun noValue() {
        assertQuery("id") {
            appendAll("id", emptyList())
        }
        assertQuery("id&optional") {
            appendAll("id", emptyList())
            appendAll("optional", emptyList())
        }
    }

    @Test
    fun emptyValue() {
        assertQuery("id=") {
            append("id", "")
        }
        assertQuery("id=&optional=") {
            append("id", "")
            append("optional", "")
        }
    }

    @Test
    fun doubleEquals() {
        assertQuery("id=1=2") {
            append("id", "1=2")
        }
    }

    @Test
    fun startIndexText() {
        assertQuery("?id=1&optional=ok%2B.plus", 1) {
            append("id", "1")
            append("optional", "ok+.plus")
        }
        assertQuery("?id=1&optional=ok%2B.plus", 6) {
            append("optional", "ok+.plus")
        }
    }

    @Test
    fun brokenTest() {
        assertQuery("&&&&") {}
        assertQuery("&=&=&") {}
    }

    @Test
    fun rawValuesWhenDecodeIsFalse() {
        assertQuery("a=c+d%21&b%20c=1", decode = false) {
            append("a", "c+d%21")
            append("b%20c", "1")
        }
    }

    @Test
    fun decodesPlusAndPercent() {
        assertQuery("a%20b=c+d%21") {
            append("a b", "c d!")
        }
    }

    @Test
    fun repeatedNames() {
        assertQuery("a=1&b=2&a=3") {
            appendAll("a", listOf("1", "3"))
            append("b", "2")
        }
    }

    @Test
    fun malformedEncodingThrows() {
        assertFailsWith<URLDecodeException> { parse("foo=%nope") }
        assertFailsWith<URLDecodeException> { parse("%zz=1") }
    }

    @Test
    fun limitTest() {
        assertQuery("redirected=true&oauth_token=token1&oauth_verifier=verifier1", limit = 1) {
            append("redirected", "true")
        }
        assertQuery("redirected=true&oauth_token=token1&oauth_verifier=verifier1", limit = 2) {
            append("redirected", "true")
            append("oauth_token", "token1")
        }
    }

    @Test
    fun `get is case-insensitive and returns first value`() {
        val q = parse("Foo=a&foo=b")
        assertEquals("a", q["FOO"])
        assertEquals(listOf("a", "b"), q.getAll("foo"))
        assertNull(q["bar"])
        assertNull(q.getAll("bar"))
    }

    @Test
    fun `valueless key returns empty string`() {
        val q = parse("empty&x=1")
        assertEquals("", q["empty"])
        assertEquals(emptyList(), q.getAll("empty"))
        assertEquals("1", parse("a&a=1")["a"])
    }

    @Test
    fun `isEmpty is true for blank segments`() {
        assertTrue(parse("").isEmpty())
        assertTrue(parse("&&").isEmpty())
        assertFalse(parse("a=1").isEmpty())
    }

    @Test
    fun `names and entries merge case variants`() {
        val q = parse("Foo=1&foo=2&Foo=3&bar=4")
        assertEquals(setOf("Foo", "bar"), q.names())
        assertEquals(listOf("1", "2", "3"), q.entries().first { it.key == "Foo" }.value)
        assertEquals(2, q.entries().size)
        assertEquals(listOf("1", "2", "3"), q.getAll("foo"))
    }

    @OptIn(InternalAPI::class)
    @Test
    fun `long query decodes plus in name`() {
        val padding = "x".repeat(200)
        val q = QueryString("/?first+name=Alice&pad=$padding")
        assertEquals("Alice", q["first name"])
        assertEquals(padding, q["pad"])
        assertEquals("first+name", QueryString("/?first+name=Alice&pad=$padding", decode = false).names().first())
    }

    @OptIn(InternalAPI::class)
    @Test
    fun `long query keeps order of differently encoded names`() {
        val q = QueryString("/?a=1&%61=2&a=3&pad=${"x".repeat(200)}")
        assertEquals(listOf("1", "2", "3"), q.getAll("a"))
    }
}
