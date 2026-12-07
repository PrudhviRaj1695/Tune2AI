package com.tune2ai.sdk

import com.tune2ai.sdk.services.ingest.TimeWindows
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class TimeWindowTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private val now = LocalDate.of(2026, 12, 7).atTime(15, 0).atZone(zone).toInstant().toEpochMilli() // a Monday

    private fun range(q: String): String? = TimeWindows.parse(q, now, zone)?.let {
        fun d(ms: Long) = java.time.Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
        "${d(it.fromMillis)}..${d(it.toMillis)}"
    }

    @Test
    fun relativePeriods() {
        assertEquals("2026-12-06..2026-12-07", range("what did I get yesterday"))
        assertEquals("2026-12-07..2026-12-08", range("messages today"))
        assertEquals("2026-11-30..2026-12-07", range("payments last week"))
        assertEquals("2026-12-07..2026-12-08", range("spent this week"))
        assertEquals("2026-11-01..2026-12-01", range("total spent last month"))
        assertEquals("2026-12-01..2026-12-08", range("spent this month"))
        assertEquals("2026-11-28..2026-12-08", range("sms from the last 10 days"))
    }

    @Test
    fun namedMonthsNeedToLookLikeDates() {
        assertEquals("2026-11-01..2026-12-01", range("Can you give total spent for month of nov"))
        assertEquals("2026-10-01..2026-11-01", range("what did I pay in October"))
        assertEquals("2025-03-01..2025-04-01", range("bills march 2025"))
        // December is the current month, so a December question is this year; a later month than now is last year.
        assertEquals("2026-12-01..2027-01-01", range("anything in december"))
        assertEquals("2026-12-01..2027-01-01", range("spent in dec"))
        assertEquals("2026-05-01..2026-06-01", range("orders in may"))
        assertNull(range("you may want to check the mar report"))
        assertNull(range("what do you know about yuvraj"))
    }
}
