package com.tune2ai.sdk.services.ingest

import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler

/**
 * Word documents (.docx). Headings keep their level (`#`, `##`…), list items become `- ` lines, and each table
 * row is written with its column names (`Item=Laptop; Price=900`) so a row stays meaningful on its own.
 * Word has no fixed pages (they depend on the printer), so passages are cited by heading.
 * ponytail: text boxes, headers/footers, footnotes and comments are not read; heading levels come from the
 * paragraph style name ("Heading 2"), so a document that styles headings by hand reads as plain paragraphs.
 */
class DocxParser : DocumentParser {
    override val format = "Word document"
    override val extensions = setOf("docx", "docm")

    override fun parse(data: ByteArray, limits: ParseLimits): ParsedDocument {
        val parts = unzip(data, limits.maxEntryBytes) { it == "word/document.xml" || it == "word/styles.xml" }
        val body = parts["word/document.xml"] ?: throw ParseException("Not a Word document")
        val names = HashMap<String, String>()
        parts["word/styles.xml"]?.let { sax(it, StyleNames(names)) }
        val sink = TextSink(limits.maxChars)
        val reader = Body(sink, names)
        sax(body, reader)
        return ParsedDocument(sink.result(), format, reader.headings, sink.warnings("document"))
    }

    /** styleId -> display name ("Heading1" -> "heading 1"), because ids are sometimes localised or custom. */
    private class StyleNames(val out: MutableMap<String, String>) : DefaultHandler() {
        private var id: String? = null

        override fun startElement(uri: String?, local: String?, qName: String, a: Attributes) {
            when (qName) {
                "w:style" -> id = a.getValue("w:styleId")
                "w:name" -> id?.let { out[it] = a.getValue("w:val").orEmpty().lowercase() }
            }
        }

        override fun endElement(uri: String?, local: String?, qName: String) {
            if (qName == "w:style") id = null
        }
    }

    private class Body(val sink: TextSink, val styleNames: Map<String, String>) : DefaultHandler() {
        var headings = 0
        private val text = StringBuilder()
        private var inText = false
        private var style: String? = null
        private var listItem = false
        private var tableDepth = 0
        private val cell = StringBuilder()
        private var rowCells = ArrayList<String>()
        private var header: List<String>? = null
        private var tableRows = 0

        override fun startElement(uri: String?, local: String?, qName: String, a: Attributes) {
            when (qName) {
                "w:p" -> { text.setLength(0); style = null; listItem = false }
                "w:pStyle" -> style = a.getValue("w:val")
                "w:numPr" -> listItem = true
                "w:t" -> inText = true
                "w:tab" -> text.append(' ')
                "w:br", "w:cr" -> text.append(' ')
                "w:tbl" -> { if (tableDepth++ == 0) { header = null; tableRows = 0 } }
                "w:tr" -> if (tableDepth == 1) rowCells = ArrayList()
                "w:tc" -> if (tableDepth == 1) cell.setLength(0)
            }
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            if (inText) text.append(ch, start, length)
        }

        override fun endElement(uri: String?, local: String?, qName: String) {
            when (qName) {
                "w:t" -> inText = false
                "w:p" -> endParagraph()
                "w:tc" -> if (tableDepth == 1) rowCells += clean(cell.toString())
                "w:tr" -> if (tableDepth == 1) endRow()
                "w:tbl" -> if (--tableDepth == 0) sink.blank()
            }
        }

        private fun endParagraph() {
            val paragraph = clean(text.toString())
            text.setLength(0)
            if (paragraph.isEmpty()) return
            if (tableDepth > 0) {
                if (cell.isNotEmpty()) cell.append(' ')
                cell.append(paragraph)
                return
            }
            val level = headingLevel(style)
            sink.blank()
            when {
                level > 0 -> { headings++; sink.line("#".repeat(level) + " " + paragraph) }
                listItem -> sink.line("- $paragraph")
                else -> sink.line(paragraph)
            }
        }

        private fun endRow() {
            val cells = rowCells
            if (cells.all { it.isEmpty() }) return
            tableRows++
            val head = header
            if (head == null) {
                header = cells
                sink.line("Table columns: " + cells.filter { it.isNotEmpty() }.joinToString(", "))
            } else {
                sink.line("Row $tableRows: " + labelled(cells.mapIndexed { i, v -> (head.getOrNull(i) ?: "") to v }))
            }
        }

        private fun headingLevel(styleId: String?): Int {
            if (styleId == null) return 0
            val name = (styleNames[styleId] ?: styleId).lowercase().replace(" ", "")
            if (name == "title") return 1
            if (name == "subtitle") return 2
            val m = Regex("heading(\\d)").matchEntire(name) ?: return 0
            return m.groupValues[1].toInt().coerceIn(1, 6)
        }
    }
}

/**
 * PowerPoint decks (.pptx). Each slide is a section `## Slide 3: Title` followed by its text, table rows and
 * speaker notes, so answers cite the slide number and title.
 * ponytail: text inside images, charts and SmartArt is not read.
 */
class PptxParser : DocumentParser {
    override val format = "PowerPoint deck"
    override val extensions = setOf("pptx", "pptm")

    override fun parse(data: ByteArray, limits: ParseLimits): ParsedDocument {
        val parts = unzip(data, limits.maxEntryBytes) { it.startsWith("ppt/slides/") || it.startsWith("ppt/notesSlides/") }
        val slides = parts.keys.mapNotNull { name -> SLIDE.matchEntire(name)?.let { it.groupValues[1].toInt() to name } }.sortedBy { it.first }
        if (slides.isEmpty()) throw ParseException("Not a PowerPoint deck")
        val sink = TextSink(limits.maxChars)
        for ((number, name) in slides) {
            val slide = SlideReader().also { sax(parts.getValue(name), it) }
            val notes = parts["ppt/slides/_rels/slide$number.xml.rels"]?.let { notesPath(it) }
                ?.let { parts[it] }?.let { bytes -> SlideReader().also { sax(bytes, it) }.bodyLines() }.orEmpty()
            sink.blank()
            sink.line("## Slide $number: " + slide.title.ifEmpty { "Untitled" })
            slide.bodyLines().forEach(sink::line)
            if (notes.isNotEmpty()) sink.line("Speaker notes: " + notes.joinToString(" "))
        }
        return ParsedDocument(sink.result(), format, slides.size, sink.warnings("deck"))
    }

    private fun notesPath(rels: ByteArray): String? {
        var found: String? = null
        sax(rels, object : DefaultHandler() {
            override fun startElement(uri: String?, local: String?, qName: String, a: Attributes) {
                val target = a.getValue("Target") ?: return
                if (qName == "Relationship" && target.contains("notesSlide")) found = "ppt/notesSlides/" + target.substringAfterLast('/')
            }
        })
        return found
    }

    private class SlideReader : DefaultHandler() {
        var title = ""
        private val body = ArrayList<String>()
        private var shapeIsTitle = false
        private var inText = false
        private val paragraph = StringBuilder()
        private var inCell = false
        private val cell = StringBuilder()
        private var row = ArrayList<String>()
        private var header: List<String>? = null
        private var inTable = false
        private var placeholderNumber = false

        fun bodyLines(): List<String> = body

        override fun startElement(uri: String?, local: String?, qName: String, a: Attributes) {
            when (qName) {
                "p:sp" -> { shapeIsTitle = false; placeholderNumber = false }
                "p:ph" -> {
                    val type = a.getValue("type")
                    if (type == "title" || type == "ctrTitle") shapeIsTitle = true
                    if (type == "sldNum" || type == "dt" || type == "ftr") placeholderNumber = true
                }
                "a:tbl" -> { inTable = true; header = null }
                "a:tr" -> row = ArrayList()
                "a:tc" -> { inCell = true; cell.setLength(0) }
                "a:t" -> inText = true
                "a:br" -> paragraph.append(' ')
            }
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            if (inText) paragraph.append(ch, start, length)
        }

        override fun endElement(uri: String?, local: String?, qName: String) {
            when (qName) {
                "a:t" -> inText = false
                "a:p" -> {
                    val text = clean(paragraph.toString())
                    paragraph.setLength(0)
                    if (text.isEmpty()) return
                    when {
                        inCell -> { if (cell.isNotEmpty()) cell.append(' '); cell.append(text) }
                        placeholderNumber -> Unit
                        shapeIsTitle -> title = if (title.isEmpty()) text else "$title $text"
                        else -> body += text
                    }
                }
                "a:tc" -> { row += clean(cell.toString()); inCell = false }
                "a:tr" -> {
                    if (row.any { it.isNotEmpty() }) {
                        val head = header
                        if (head == null) { header = row; body += "Table columns: " + row.filter { it.isNotEmpty() }.joinToString(", ") }
                        else body += labelled(row.mapIndexed { i, v -> (head.getOrNull(i) ?: "") to v })
                    }
                }
                "a:tbl" -> inTable = false
            }
        }
    }

    private companion object {
        val SLIDE = Regex("ppt/slides/slide(\\d+)\\.xml")
    }
}
