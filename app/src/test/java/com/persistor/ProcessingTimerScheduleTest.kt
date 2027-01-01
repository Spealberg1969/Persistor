package com.persistor

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

class ProcessingTimerScheduleTest {
    private val utc = ZoneId.of("UTC")

    @Test
    fun schedulesLaterTimeToday() {
        val now = LocalDateTime.of(2026, 12, 2, 9, 36).atZone(utc).toInstant().toEpochMilli()
        val expected = LocalDateTime.of(2026, 12, 2, 16, 45).atZone(utc).toInstant().toEpochMilli()

        assertEquals(expected, nextProcessingTimerMillis(16, 45, now, utc))
    }

    @Test
    fun schedulesTomorrowWhenChosenTimeHasPassed() {
        val now = LocalDateTime.of(2026, 12, 2, 18, 0).atZone(utc).toInstant().toEpochMilli()
        val expected = LocalDateTime.of(2026, 12, 3, 7, 30).atZone(utc).toInstant().toEpochMilli()

        assertEquals(expected, nextProcessingTimerMillis(7, 30, now, utc))
    }

    @Test
    fun equalCurrentTimeMeansNextDayRatherThanImmediateLaunch() {
        val now = LocalDateTime.of(2026, 12, 2, 16, 45).atZone(utc).toInstant().toEpochMilli()

        assertEquals(
            LocalDateTime.of(2026, 12, 3, 16, 45).atZone(utc).toInstant().toEpochMilli(),
            nextProcessingTimerMillis(16, 45, now, utc),
        )
    }

    @Test
    fun handlesMidnightRollover() {
        val now = LocalDateTime.of(2026, 12, 2, 23, 59).atZone(utc).toInstant().toEpochMilli()
        val expected = LocalDateTime.of(2026, 12, 3, 0, 5).atZone(utc).toInstant().toEpochMilli()

        assertEquals(expected, nextProcessingTimerMillis(0, 5, now, utc))
    }

    @Test
    fun invalidClockValuesAreRejected() {
        val now = LocalDate.of(2026, 12, 2).atStartOfDay(utc).toInstant().toEpochMilli()

        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            nextProcessingTimerMillis(24, 0, now, utc)
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            nextProcessingTimerMillis(12, 60, now, utc)
        }
    }

    @Test
    fun countdownSecondsRoundUpAndNeverGoBelowZero() {
        assertEquals(10L, countdownSecondsRemaining(10_000L, 0L))
        assertEquals(1L, countdownSecondsRemaining(10_000L, 9_001L))
        assertEquals(0L, countdownSecondsRemaining(10_000L, 10_000L))
        assertEquals(0L, countdownSecondsRemaining(10_000L, 10_500L))
    }
}
