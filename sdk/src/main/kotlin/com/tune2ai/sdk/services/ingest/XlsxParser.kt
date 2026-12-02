package com.tune2ai.sdk.services.ingest

import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler
import java.math.BigDecimal
import java.math.MathContext
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.TreeMap

/**
 * Excel workbooks (.xlsx). Every sheet becomes sections of rows, each row written with its column names:
 *
 * ```
 * ## Sheet: Sales (rows 2–41)
 * Columns: Region, Quarter, Revenue
 * Row 2: Region=North; Quarter=Q1; Revenue=120000
 * ```
 *
 * so a search hit says which sheet and rows it came from, and a passage holding one row still says what each
 * number means. Dates are converted from Excel's serial numbers. Formulas are read as the value Excel last stored.
 * ponytail: merged cells and cell comments are not read; charts and images are ignored.
 */
class XlsxParser : DocumentParser {
    override val format = "Excel workbook"
    override val extensions = setOf("xlsx", "xlsm")

    override fun parse(data: ByteArray, limits: ParseLimits): ParsedDocument {
        val parts = unzip(data, limits.maxEntryBytes) { it.startsWith("xl/") && (it.endsWith(".xml") || it.endsWith(".rels")) }
        val workbook = parts["xl/workbook.xml"] ?: throw ParseException("Not an Excel workbook")

        val sheets = ArrayList<Pair<String, String?>>() // name, relationship id
        sax(workbook, object : DefaultHandler() {
            override fun startElement(uri: String?, local: String?, qName: String, a: Attributes) {
                if (qName == "sheet") sheets += (a.getValue("name") ?: "Sheet ${sheets.size + 1}") to (a.get("r:id", "id"))
            }
        })
        val targets = HashMap<String, String>()
        parts["xl/_rels/workbook.xml.rels"]?.let { rels ->
            sax(rels, object : DefaultHandler() {
                override fun startElement(uri: String?, local: String?, qName: String, a: Attributes) {
                    if (qName != "Relationship") return
                    val id = a.getValue("Id") ?: return
                    val target = a.getValue("Target") ?: return
                    targets[id] = if (target.startsWith("/")) target.drop(1) else "xl/$target"
                }
            })
        }

        val shared = ArrayList<String>()
        parts["xl/sharedStrings.xml"]?.let { sax(it, SharedStrings(shared)) }
        val dateFormats = parts["xl/styles.xml"]?.let { bytes -> Styles().also { sax(bytes, it) }.dateStyles() } ?: emptySet()

        val sink = TextSink(limits.maxChars)
        sheets.forEachIndexed { i, (name, relId) ->
            val path = relId?.let { targets[it] } ?: "xl/worksheets/sheet${i + 1}.xml"
            val bytes = parts[path] ?: return@forEachIndexed
            val handler = SheetReader(shared, dateFormats, limits.maxChars * 2)
            sax(bytes, handler)
            writeSheet(sink, name, handler.rows)
        }
        if (sheets.isEmpty()) throw ParseException("This workbook has no sheets")
        return ParsedDocument(sink.result(), format, sheets.size, sink.warnings("workbook"))
    }

    private class Row(val number: Int) {
        val cells = TreeMap<Int, String>()
    }

    private fun writeSheet(sink: TextSink, name: String, rows: List<Row>) {
        val filled = rows.filter { r -> r.cells.values.any { it.isNotBlank() } }
        if (filled.isEmpty()) return
        // The first row is the header when it is made of two or more text labels (not numbers).
        val first = filled.first()
        val hasHeader = first.cells.size >= 2 && first.cells.values.all { it.isNotBlank() && it.toDoubleOrNull() == null }
        val header: Map<Int, String> = if (hasHeader) first.cells else emptyMap()
        val data = if (hasHeader) filled.drop(1) else filled
        val columns = (data.flatMap { it.cells.keys } + header.keys).toSortedSet()
        val columnLine = columns.joinToString(", ") { header[it] ?: columnLetters(it) }
        if (data.isEmpty()) {
            sink.blank(); sink.line("## Sheet: $name"); sink.line("Columns: $columnLine")
            return
        }
        data.chunked(BLOCK_ROWS).forEachIndexed { block, group ->
            sink.blank()
            sink.line("## Sheet: $name (rows ${group.first().number}–${group.last().number})")
            if (block == 0) sink.line("Columns: $columnLine")
            for (row in group) {
                sink.line("Row ${row.number}: " + labelled(row.cells.map { (col, value) -> (header[col] ?: columnLetters(col)) to value }))
            }
        }
    }

    private class SharedStrings(val out: MutableList<String>) : DefaultHandler() {
        private var text = StringBuilder()
        private var inT = false
        private var inPhonetic = false

        override fun startElement(uri: String?, local: String?, qName: String, a: Attributes) {
            when (qName) {
                "si" -> text = StringBuilder()
                "rPh" -> inPhonetic = true
                "t" -> inT = !inPhonetic
            }
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            if (inT) text.append(ch, start, length)
        }

        override fun endElement(uri: String?, local: String?, qName: String) {
            when (qName) {
                "t" -> inT = false
                "rPh" -> inPhonetic = false
                "si" -> out += text.toString()
            }
        }
    }

    /** Which cell styles show a date, from the number formats in styles.xml. */
    private class Styles : DefaultHandler() {
        private val custom = HashMap<Int, String>()
        private val xfs = ArrayList<Int>()
        private var inCellXfs = false

        override fun startElement(uri: String?, local: String?, qName: String, a: Attributes) {
            when (qName) {
                "numFmt" -> a.getValue("numFmtId")?.toIntOrNull()?.let { custom[it] = a.getValue("formatCode").orEmpty() }
                "cellXfs" -> inCellXfs = true
                "xf" -> if (inCellXfs) xfs += a.getValue("numFmtId")?.toIntOrNull() ?: 0
            }
        }

        override fun endElement(uri: String?, local: String?, qName: String) {
            if (qName == "cellXfs") inCellXfs = false
        }

        fun dateStyles(): Set<Int> = xfs.withIndex().filter { (_, fmt) -> isDate(fmt) }.map { it.index }.toSet()

        private fun isDate(fmt: Int): Boolean {
            if (fmt in 14..22 || fmt in 27..36 || fmt in 45..47 || fmt in 50..58) return true
            val code = custom[fmt] ?: return false
            val bare = code.replace(Regex("\"[^\"]*\"|\\[[^\\]]*]|\\\\."), "")
            return Regex("[dyhms]", RegexOption.IGNORE_CASE).containsMatchIn(bare)
        }
    }

    private class SheetReader(val shared: List<String>, val dateStyles: Set<Int>, val charBudget: Int) : DefaultHandler() {
        val rows = ArrayList<Row>()
        private var row: Row? = null
        private var col = 0
        private var type: String? = null
        private var style = -1
        private var value = StringBuilder()
        private var inValue = false
        private var inInline = false
        private var inInlineText = false
        private var consumed = 0
        private var nextRow = 1

        override fun startElement(uri: String?, local: String?, qName: String, a: Attributes) {
            when (qName) {
                "row" -> {
                    val n = a.getValue("r")?.toIntOrNull() ?: nextRow
                    nextRow = n + 1
                    row = Row(n)
                    col = 0
                }
                "c" -> {
                    a.getValue("r")?.let { col = columnIndex(it) }
                    type = a.getValue("t")
                    style = a.getValue("s")?.toIntOrNull() ?: -1
                    value = StringBuilder()
                }
                "v" -> inValue = true
                "is" -> inInline = true
                "t" -> if (inInline) inInlineText = true
            }
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            if (inValue || inInlineText) value.append(ch, start, length)
        }

        override fun endElement(uri: String?, local: String?, qName: String) {
            when (qName) {
                "v" -> inValue = false
                "t" -> inInlineText = false
                "is" -> inInline = false
                "c" -> {
                    val current = row ?: return
                    if (consumed > charBudget) return // far more than will be indexed: stop collecting
                    val text = cellText(value.toString().trim())
                    if (text.isNotEmpty()) {
                        current.cells[col] = text
                        consumed += text.length
                    }
                    col++
                }
                "row" -> {
                    row?.let { if (it.cells.isNotEmpty()) rows += it }
                    row = null
                }
            }
        }

        private fun cellText(raw: String): String = when (type) {
            "s" -> raw.toIntOrNull()?.let { shared.getOrNull(it) }.orEmpty()
            "b" -> if (raw == "1") "TRUE" else "FALSE"
            "e" -> ""
            "str", "inlineStr", "d" -> raw
            else -> number(raw)
        }

        private fun number(raw: String): String {
            val d = raw.toDoubleOrNull() ?: return raw
            if (style in dateStyles && d > 0 && d < 2_958_466) {
                val date = LocalDate.of(1899, 12, 30).plusDays(Math.floor(d).toLong())
                val seconds = Math.round((d - Math.floor(d)) * 86_400)
                return if (seconds == 0L) date.toString() else LocalDateTime.of(date, java.time.LocalTime.ofSecondOfDay(seconds % 86_400)).toString().replace('T', ' ')
            }
            return BigDecimal(raw).round(MathContext(12)).stripTrailingZeros().toPlainString()
        }
    }

    private companion object {
        const val BLOCK_ROWS = 40
    }
}
