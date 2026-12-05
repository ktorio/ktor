/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.tests.http

import io.ktor.http.*
import kotlin.test.Test
import kotlin.test.assertEquals

class QueryStringParametersTest : QueryParametersTestBase() {

    override fun parse(query: String, startIndex: Int, limit: Int?, decode: Boolean): Parameters =
        QueryStringParameters(query.substring(startIndex), decode, limit ?: 1000)

    @Test
    fun `plus in name is decoded to space`() {
        assertEquals("Alice", parse("first+name=Alice")["first name"])
    }
}
