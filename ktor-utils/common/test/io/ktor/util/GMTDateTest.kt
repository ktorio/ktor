/*
* Copyright 2014-2021 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
*/

package io.ktor.util

import io.ktor.util.date.*
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

@OptIn(ExperimentalTime::class)
class GMTDateTest {

    @Test
    fun testConstruction() {
        val first = GMTDate()
        val second = GMTDate(timestamp = first.timestamp)

        val third = GMTDate(
            first.seconds,
            first.minutes,
            first.hours,
            first.dayOfMonth,
            first.month,
            first.year
        )

        assertEquals(first, second)
        assertEquals(first.timestamp / 1000, third.timestamp / 1000)
    }

    @Test
    fun testComparison() {
        val before = GMTDate(1L)
        val after = GMTDate(3L)
        val inTheMiddle = GMTDate(2L)

        assertTrue { before < after }
        assertTrue { inTheMiddle in before..after }

        val farDate = GMTDate(after.timestamp * 1000)

        assertTrue { farDate > before }
        assertTrue { farDate > after }
        assertTrue { before < farDate }
        assertTrue { farDate == farDate }
        assertEquals(0, farDate.compareTo(farDate))
    }

    @Test
    fun testDurationArithmetic() {
        val now = GMTDate()
        val plus10Secs = now + 10.seconds
        assertTrue { now < plus10Secs }
        assertEquals(now.plus(10_000), plus10Secs)
        assertEquals(now, plus10Secs - 10.seconds)
    }

    @Test
    fun `convert instant to GMTDate`() {
        val instant = Instant.fromEpochMilliseconds(1_700_000_000_123)
        assertEquals(GMTDate(1_700_000_000_123), instant.toGMTDate())
    }

    @Test
    fun `convert to instant and back`() {
        val date = GMTDate(1_700_000_000_123)
        assertEquals(Instant.fromEpochMilliseconds(1_700_000_000_123), date.toInstant())
        assertEquals(date, date.toInstant().toGMTDate())
    }

    @Test
    fun `convert instant before epoch to GMTDate`() {
        val date = Instant.fromEpochMilliseconds(-1).toGMTDate()
        assertEquals(-1, date.timestamp)
        assertEquals(1969, date.year)
    }

    @Test
    fun `day of year is one-based`() {
        fun dayOfYear(timestamp: Long) = GMTDate(timestamp).dayOfYear

        assertEquals(1, dayOfYear(43_200_000)) // 1970-01-01
        assertEquals(61, dayOfYear(1_709_294_400_000)) // 2024-03-01
        assertEquals(365, dayOfYear(1_704_024_000_000)) // 2023-12-31
        assertEquals(366, dayOfYear(1_735_646_400_000)) // 2024-12-31
        assertEquals(366, dayOfYear(978_264_000_000)) // 2000-12-31
        assertEquals(365, dayOfYear(-43_200_000)) // 1969-12-31
    }
}
