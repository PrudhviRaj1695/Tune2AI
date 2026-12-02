package com.tune2ai.sdk.services.ingest

/**
 * Delimited text (.csv, .tsv). The first line is the header; each record is written with its column names and
 * its line number (`Row 7: Name=Asha; Amount=500`), in sections of 40 rows (`## Rows 2–41`) so a citation names
 * the rows. Quoted fields, doubled quotes and line breaks inside quotes are handled; the delimiter (comma,
 * semicolon, tab) is detected from the header.
 */
class CsvParser : DocumentParser {
    override val format = "Table (CSV)"
    override val extensions = setOf("csv", "tsv")

    override fun parse(data: ByteArray, limits: ParseLimits): ParsedDocument {
        val text = String(data, Charsets.UTF_8).removePrefix("﻿")
        val firstLine = text.lineSequence().firstOrNull().orEmpty()
        val delimiter = listOf(',', ';', '\t', '|').maxByOrNull { d -> firstLine.count { it == d } }?.takeIf { firstLine.contains(it) } ?: ','
        val records = records(text, delimiter)
        if (records.isEmpty()) return ParsedDocument("", format, 0)
        val header = records.first().second.map { it.trim() }
        val sink = TextSink(limits.maxChars)
        val data = records.drop(1)
        if (data.isEmpty()) sink.line("Columns: " + header.joinToString(", "))
        data.chunked(BLOCK_ROWS).forEachIndexed { block, group ->
            sink.blank()
            sink.line("## Rows ${group.first().first}–${group.last().first}")
            if (block == 0) sink.line("Columns: " + header.joinToString(", "))
            for ((line, fields) in group) {
                sink.line("Row $line: " + labelled(fields.mapIndexed { i, v -> (header.getOrNull(i) ?: "Column ${i + 1}") to v.trim() }))
            }
        }
        return ParsedDocument(sink.result(), format, 1, sink.warnings("file"))
    }

    /** Records with the line each starts on (1 is the header). */
    private fun records(text: String, delimiter: Char): List<Pair<Int, List<String>>> {
        val out = ArrayList<Pair<Int, List<String>>>()
        val fields = ArrayList<String>()
        val field = StringBuilder()
        var quoted = false
        var line = 1
        var startLine = 1
        fun endRecord() {
            fields += field.toString(); field.setLength(0)
            if (fields.any { it.isNotBlank() }) out += startLine to ArrayList(fields)
            fields.clear()
        }
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            when {
                quoted && ch == '"' && text.getOrNull(i + 1) == '"' -> { field.append('"'); i++ }
                ch == '"' -> quoted = !quoted
                quoted -> { field.append(ch); if (ch == '\n') line++ }
                ch == delimiter -> { fields += field.toString(); field.setLength(0) }
                ch == '\n' -> { endRecord(); line++; startLine = line }
                ch == '\r' -> Unit
                else -> field.append(ch)
            }
            i++
        }
        if (field.isNotEmpty() || fields.isNotEmpty()) endRecord()
        return out
    }

    private companion object {
        const val BLOCK_ROWS = 40
    }
}

/**
 * Web pages and XML (.html, .htm, .xhtml, .xml): headings become `#` sections, paragraphs and list items their
 * own lines, table rows `a | b | c`; scripts, styles and markup are dropped and entities decoded.
 */
class HtmlParser : DocumentParser {
    override val format = "Web page"
    override val extensions = setOf("html", "htm", "xhtml", "xml")

    override fun parse(data: ByteArray, limits: ParseLimits): ParsedDocument {
        var s = String(data, Charsets.UTF_8)
        s = s.replace(Regex("(?is)<(script|style|head|svg|noscript)[^>]*>.*?</\\1>"), " ")
        s = s.replace(Regex("(?is)<!--.*?-->"), " ")
        s = s.replace(Regex("(?is)<h([1-6])[^>]*>(.*?)</h\\1>")) { m -> "\n\n" + "#".repeat(m.groupValues[1].toInt()) + " " + m.groupValues[2].replace(Regex("<[^>]+>"), "") + "\n\n" }
        s = s.replace(Regex("(?i)</(p|div|li|tr|section|article|br|ul|ol|table)>|<br\\s*/?>"), "\n")
        s = s.replace(Regex("(?i)</t[dh]>"), " | ")
        s = s.replace(Regex("(?s)<[^>]+>"), " ")
        val lines = decodeEntities(s).lines().map { line -> clean(line).trim(' ', '|') }
        val sink = TextSink(limits.maxChars)
        var blank = true
        var headings = 0
        for (line in lines) {
            if (line.isEmpty()) { if (!blank) sink.blank(); blank = true; continue }
            if (line.startsWith("#")) headings++
            sink.line(line); blank = false
        }
        return ParsedDocument(sink.result(), format, headings, sink.warnings("page"))
    }
}

/** The five XML entities and numeric references (&#233; &#xE9;), plus &nbsp;. */
internal fun decodeEntities(s: String): String {
    if (!s.contains('&')) return s
    return Regex("&(#x[0-9a-fA-F]+|#\\d+|amp|lt|gt|quot|apos|nbsp);").replace(s) { m ->
        val e = m.groupValues[1]
        when {
            e == "amp" -> "&"; e == "lt" -> "<"; e == "gt" -> ">"; e == "quot" -> "\""; e == "apos" -> "'"; e == "nbsp" -> " "
            e.startsWith("#x") -> e.drop(2).toIntOrNull(16)?.let { String(Character.toChars(it)) } ?: m.value
            else -> e.drop(1).toIntOrNull()?.let { String(Character.toChars(it)) } ?: m.value
        }
    }
}
