package com.persistor

import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId

/**
 * Возвращает ближайшее строго будущее наступление местного времени hour:minute.
 * Если сегодня время уже прошло или совпало с now, выбирается следующий календарный день.
 */
internal fun nextProcessingTimerMillis(
    hour: Int,
    minute: Int,
    nowMillis: Long,
    zoneId: ZoneId = ZoneId.systemDefault(),
): Long {
    require(hour in 0..23) { "Hour must be in 0..23" }
    require(minute in 0..59) { "Minute must be in 0..59" }

    val now = Instant.ofEpochMilli(nowMillis)
    val localNow = now.atZone(zoneId)
    val time = LocalTime.of(hour, minute)
    var candidate = localNow.toLocalDate().atTime(time).atZone(zoneId)
    if (!candidate.toInstant().isAfter(now)) {
        candidate = localNow.toLocalDate().plusDays(1).atTime(time).atZone(zoneId)
    }
    return candidate.toInstant().toEpochMilli()
}

internal fun countdownSecondsRemaining(endAtMillis: Long, nowMillis: Long): Long =
    ((endAtMillis - nowMillis).coerceAtLeast(0L) + 999L) / 1000L
