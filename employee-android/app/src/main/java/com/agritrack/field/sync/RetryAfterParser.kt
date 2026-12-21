package com.agritrack.field.sync

import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * Pure parser for HTTP `Retry-After` response headers supporting both delta-seconds
 * and RFC-1123 HTTP-date forms with conservative safety bounds.
 */
object RetryAfterParser {
    const val MIN_DELAY_MS: Long = 10_000L
    const val DEFAULT_FALLBACK_DELAY_MS: Long = 60_000L
    const val MAX_DELAY_MS: Long = 15L * 60L * 1000L

    fun parseDelayMs(
        headerValue: String?,
        nowEpochMs: Long = System.currentTimeMillis()
    ): Long? {
        val trimmed = headerValue?.trim()?.takeIf { it.isNotEmpty() } ?: return null

        val rawDelayMs: Long = trimmed.toLongOrNull()?.let { seconds ->
            when {
                seconds <= 0L -> MIN_DELAY_MS
                seconds > MAX_DELAY_MS / 1000L -> MAX_DELAY_MS
                else -> seconds * 1000L
            }
        } ?: runCatching {
            val targetMs = ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME)
                .toInstant()
                .toEpochMilli()
            targetMs - nowEpochMs
        }.getOrNull() ?: return null

        return rawDelayMs.coerceIn(MIN_DELAY_MS, MAX_DELAY_MS)
    }
}
