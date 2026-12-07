package com.tune2ai.sdk.services.verify

import java.math.BigDecimal

/**
 * What [AnswerCheck] found: how many figures, dates and named items the answer states ([checked]) and which of them
 * do not appear in what the model was given ([unsupported]), in the order the answer states them.
 */
class AnswerCheckResult(val checked: Int, val unsupported: List<String>) {
    val supported: Boolean get() = unsupported.isEmpty()
}

/**
 * Checks an answer against the text the model was given (the system prompt with the retrieved passages, and the
 * user's messages). Small on-device models invent figures and names that read as plausible; this catches the ones
 * that appear nowhere in the evidence, so the app can mark them instead of presenting them as facts.
 *
 * Checked: every number (amounts, counts, percentages, times; "1,00,000" and "100000.00" are the same value), every
 * date written with digits, and every **bold** item (the answer layout bolds figures and names). Not checked:
 * citation markers like [1], list numbering, and the layout's own labels. A figure the model computed (a sum, a
 * difference) is reported as unsupported, which is right: it was not read from the user's data.
 * ponytail: literal matching. A paraphrased name ("Bob" for "Robert") is reported unsupported, and a figure that
 * appears in the evidence in an unrelated place counts as supported. An entailment model would close both gaps.
 */
object AnswerCheck {
    private val CITATION = Regex("\\[\\d+(?:\\s*[,–-]\\s*\\d+)*]")
    private val LIST_NUMBER = Regex("(?m)^\\s*\\d+[.)]\\s")
    private val DATE = Regex("\\b\\d{1,4}[-/.]\\d{1,2}[-/.]\\d{1,4}\\b")
    private val NUMBER = Regex("(?<![\\w.])\\d[\\d,]*(?:\\.\\d+)?(?![\\w])")
    private val BOLD = Regex("\\*\\*([^*\\n]{1,80})\\*\\*")
    private val LABELS = setOf("answer", "details", "sources", "summary", "note", "total", "yes", "no")

    @JvmStatic
    fun check(answer: String, evidence: String): AnswerCheckResult {
        val text = LIST_NUMBER.replace(CITATION.replace(answer, " "), " ")
        val evidenceNumbers = numbers(evidence)
        val evidenceDates = DATE.findAll(evidence).map { normalizeDate(it.value) }.toSet()
        val evidenceText = normalize(evidence)
        val claims = LinkedHashMap<String, Boolean>() // claim as written -> supported

        DATE.findAll(text).forEach { m -> claims.putIfAbsent(m.value, normalizeDate(m.value) in evidenceDates || normalize(m.value) in evidenceText) }
        val withoutDates = DATE.replace(text, " ")
        NUMBER.findAll(withoutDates).forEach { m ->
            val value = value(m.value) ?: return@forEach
            if (value.signum() == 0 || isSmallCount(m.value)) return@forEach // "0", and counts like 2 or 3, are too common to judge
            claims.putIfAbsent(m.value, evidenceNumbers.any { it.compareTo(value) == 0 })
        }
        BOLD.findAll(answer).forEach { m ->
            val item = CITATION.replace(m.groupValues[1], "").trim().trimEnd(':', '.', ',')
            val key = normalize(item)
            if (key.isBlank() || key.trim() in LABELS || NUMBER.matches(item.trim())) return@forEach
            if (NUMBER.containsMatchIn(item)) return@forEach // its figures were checked above
            claims.putIfAbsent(item, key in evidenceText || words(key).all { it.length < 3 || it in evidenceText })
        }
        return AnswerCheckResult(claims.size, claims.filterValues { !it }.keys.toList())
    }

    private fun numbers(text: String): List<BigDecimal> = NUMBER.findAll(DATE.replace(text, " ")).mapNotNull { value(it.value) }.toList()

    private fun value(raw: String): BigDecimal? = runCatching { BigDecimal(raw.replace(",", "")) }.getOrNull()

    /** 1 to 9 written alone: counts and step numbers, which almost any text contains. */
    private fun isSmallCount(raw: String) = raw.length == 1

    private fun normalize(s: String) = " " + s.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim() + " "

    private fun words(normalized: String) = normalized.trim().split(' ').filter { it.isNotEmpty() }.map { " $it " }

    /** "07-12-2026", "7/12/2026" and "07.12.26" compare equal by their numbers, not their separators or padding. */
    private fun normalizeDate(s: String) = s.split('-', '/', '.').joinToString("-") { it.trimStart('0').ifEmpty { "0" }.takeLast(4).let { p -> if (p.length == 4) p.takeLast(2) else p } }
}
