package com.tune2ai.sdk.services.ingest

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.Month
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

/** A span of time a question asks about: [fromMillis] inclusive, [toMillis] exclusive. */
class TimeWindow(val fromMillis: Long, val toMillis: Long, val label: String)

/**
 * Finds the period a question is about ("yesterday", "last week", "in October", "last 10 days") so a search can look at
 * every message in it instead of only the newest ones. Returns null when the question names no period.
 * A bare month name counts only when it is clearly a date: "in/of/for/during/since May", a full name other than "may",
 * or a month followed by a year, so "may" and "mar" as ordinary words are not read as dates.
 */
object TimeWindows {
    private val MONTHS = Month.values().associateBy { it.name.lowercase() } +
        Month.values().associateBy { it.name.lowercase().take(3) } + mapOf("sept" to Month.SEPTEMBER)
    private val PREPOSITION = Regex("\\b(?:in|of|for|during|since|from|on|till|until)\\s+(?:the\\s+month\\s+of\\s+)?([a-z]{3,9})\\b(?:\\s+(\\d{4}))?")
    private val MONTH_YEAR = Regex("\\b([a-z]{3,9})\\s+(\\d{4})\\b")
    private val LAST_DAYS = Regex("\\b(?:last|past|previous)\\s+(\\d{1,3})\\s+days?\\b")

    @JvmStatic
    fun parse(question: String, nowMillis: Long, zone: ZoneId): TimeWindow? {
        val q = question.lowercase()
        val today = java.time.Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
        fun day(d: LocalDate) = d.atStartOfDay(zone).toInstant().toEpochMilli()
        fun span(from: LocalDate, toExclusive: LocalDate, label: String) = TimeWindow(day(from), day(toExclusive), label)
        return when {
            Regex("\\byesterday\\b").containsMatchIn(q) -> span(today.minusDays(1), today, "yesterday")
            Regex("\\btoday\\b").containsMatchIn(q) -> span(today, today.plusDays(1), "today")
            Regex("\\blast week\\b").containsMatchIn(q) -> {
                val start = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).minusWeeks(1)
                span(start, start.plusWeeks(1), "last week")
            }
            Regex("\\bthis week\\b").containsMatchIn(q) -> span(today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)), today.plusDays(1), "this week")
            Regex("\\blast month\\b").containsMatchIn(q) -> {
                val start = today.withDayOfMonth(1).minusMonths(1)
                span(start, start.plusMonths(1), "last month")
            }
            Regex("\\bthis month\\b").containsMatchIn(q) -> span(today.withDayOfMonth(1), today.plusDays(1), "this month")
            else -> LAST_DAYS.find(q)?.let { m ->
                val n = m.groupValues[1].toInt().coerceIn(1, 366)
                span(today.minusDays(n.toLong() - 1), today.plusDays(1), "last $n days")
            } ?: namedMonth(q, today)?.let { (month, year) ->
                val start = LocalDate.of(year, month, 1)
                span(start, start.plusMonths(1), "${month.name.lowercase().replaceFirstChar { it.uppercase() }} $year")
            }
        }
    }

    private fun namedMonth(q: String, today: LocalDate): Pair<Month, Int>? {
        fun pick(word: String, year: String?, needsContext: Boolean): Pair<Month, Int>? {
            val month = MONTHS[word] ?: return null
            if (needsContext && year == null && word == "may") return null
            val y = year?.toIntOrNull() ?: (if (month.value > today.monthValue) today.year - 1 else today.year)
            return month to y
        }
        PREPOSITION.findAll(q).forEach { m -> pick(m.groupValues[1], m.groupValues[2].ifEmpty { null }, false)?.let { return it } }
        MONTH_YEAR.findAll(q).forEach { m -> pick(m.groupValues[1], m.groupValues[2], false)?.let { return it } }
        // A full month name on its own ("transactions november") is a date; short forms ("nov", "mar", "may") are not.
        Regex("\\b([a-z]{4,9})\\b").findAll(q).forEach { m -> if (m.groupValues[1] != "may") pick(m.groupValues[1], null, true)?.let { return it } }
        return null
    }
}
