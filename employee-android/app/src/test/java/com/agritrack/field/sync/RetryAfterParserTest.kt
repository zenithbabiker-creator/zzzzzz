package com.agritrack.field.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

class RetryAfterParserTest {

    private val fixedNowMs = Instant.parse("2026-12-21T10:00:00Z").toEpochMilli()

    @Test
    fun `parses valid delta-seconds inside bounds`() {
        assertEquals(45_000L, RetryAfterParser.parseDelayMs("45", fixedNowMs))
        assertEquals(120_000L, RetryAfterParser.parseDelayMs("  120  ", fixedNowMs))
    }

    @Test
    fun `clamps zero negative and oversized delta-seconds`() {
        assertEquals(RetryAfterParser.MIN_DELAY_MS, RetryAfterParser.parseDelayMs("0", fixedNowMs))
        assertEquals(RetryAfterParser.MIN_DELAY_MS, RetryAfterParser.parseDelayMs("-5", fixedNowMs))
        assertEquals(RetryAfterParser.MIN_DELAY_MS, RetryAfterParser.parseDelayMs("2", fixedNowMs))
        assertEquals(RetryAfterParser.MAX_DELAY_MS, RetryAfterParser.parseDelayMs("999999", fixedNowMs))
    }

    @Test
    fun `parses RFC-1123 HTTP-date relative to controllable clock`() {
        val futureDate = ZonedDateTime.ofInstant(
            Instant.ofEpochMilli(fixedNowMs + 90_000L),
            ZoneOffset.UTC
        ).format(DateTimeFormatter.RFC_1123_DATE_TIME)

        assertEquals(90_000L, RetryAfterParser.parseDelayMs(futureDate, fixedNowMs))

        val pastDate = ZonedDateTime.ofInstant(
            Instant.ofEpochMilli(fixedNowMs - 30_000L),
            ZoneOffset.UTC
        ).format(DateTimeFormatter.RFC_1123_DATE_TIME)

        assertEquals(RetryAfterParser.MIN_DELAY_MS, RetryAfterParser.parseDelayMs(pastDate, fixedNowMs))

        val farFutureDate = ZonedDateTime.ofInstant(
            Instant.ofEpochMilli(fixedNowMs + 7_200_000L),
            ZoneOffset.UTC
        ).format(DateTimeFormatter.RFC_1123_DATE_TIME)

        assertEquals(RetryAfterParser.MAX_DELAY_MS, RetryAfterParser.parseDelayMs(farFutureDate, fixedNowMs))
    }

    @Test
    fun `returns null for blank or malformed values`() {
        assertNull(RetryAfterParser.parseDelayMs(null, fixedNowMs))
        assertNull(RetryAfterParser.parseDelayMs("", fixedNowMs))
        assertNull(RetryAfterParser.parseDelayMs("   ", fixedNowMs))
        assertNull(RetryAfterParser.parseDelayMs("not-a-date", fixedNowMs))
        assertNull(RetryAfterParser.parseDelayMs("12.5", fixedNowMs))
    }
}
