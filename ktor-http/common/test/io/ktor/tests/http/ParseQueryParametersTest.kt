/*
 * Copyright 2014-2019 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.tests.http

import io.ktor.http.*
import io.ktor.utils.io.InternalAPI

class ParseQueryParametersTest : QueryParametersTestBase() {

    @OptIn(InternalAPI::class)
    override fun parse(query: String, startIndex: Int, limit: Int?, decode: Boolean): Parameters =
        parseQueryString(query, startIndex, limit ?: 1000, decode)
            .withEmptyStringForValuelessKeys() // expected behavior for all server engines
}
