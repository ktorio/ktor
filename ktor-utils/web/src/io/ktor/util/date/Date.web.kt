/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.util.date

private val DAYS_BEFORE_MONTH = intArrayOf(0, 31, 59, 90, 120, 151, 181, 212, 243, 273, 304, 334)

/**
 * Returns the day of the year, from 1 to 366, for the given [year], zero-based [monthIndex] and [dayOfMonth].
 */
internal fun dayOfYear(year: Int, monthIndex: Int, dayOfMonth: Int): Int {
    val isLeapYear = year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)
    val leapDay = if (isLeapYear && monthIndex > 1) 1 else 0
    return DAYS_BEFORE_MONTH[monthIndex] + dayOfMonth + leapDay
}
