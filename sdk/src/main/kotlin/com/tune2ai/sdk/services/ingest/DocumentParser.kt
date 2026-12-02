package com.tune2ai.sdk.services.ingest

import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.StringReader

/**
 * Limits a parser works within. A document longer than [maxChars] is cut and says so in
 * [ParsedDocument.warnings]; a zip member larger than [maxEntryBytes] when unpacked is refused (zip bombs).
 */
data class ParseLimits @JvmOverloads constructor(
    val maxChars: Int = 400_000,
    val maxEntryBytes: Long = 48L * 1024 * 1024,
)

/**
 * Text of a document with its structure kept as Markdown-style headings, which the chunker turns into section
 * names and citations: `## Sheet: Sales (rows 2–41)`, `## Slide 3: Roadmap`, `# Heading` for Word headings.
 *
 * @param units pages, sheets or slides found, for the Sources list.
 */
class ParsedDocument(
    val text: String,
    val format: String,
    val units: Int,
    val warnings: List<String> = emptyList(),
) {
    val truncated: Boolean get() = warnings.any { it.startsWith(TRUNCATED) }

    companion object {
        const val TRUNCATED = "Only the first"
    }
}

/** Reads one family of file formats. Pure Kotlin, no Android types, so every parser runs in JVM tests. */
interface DocumentParser {
    val format: String
    val extensions: Set<String>

    /** @throws ParseException when the bytes are not a valid document of this format. */
    @Throws(ParseException::class)
    fun parse(data: ByteArray, limits: ParseLimits = ParseLimits()): ParsedDocument
}

class ParseException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** The parsers available, found by file extension. Add a format by passing another [DocumentParser]. */
class DocumentParsers @JvmOverloads constructor(private val parsers: List<DocumentParser> = DEFAULT) {
    fun supports(extension: String): Boolean = parserFor(extension) != null
    fun parserFor(extension: String): DocumentParser? = parsers.firstOrNull { extension.lowercase() in it.extensions }

    @JvmOverloads
    @Throws(ParseException::class)
    fun parse(extension: String, data: ByteArray, limits: ParseLimits = ParseLimits()): ParsedDocument =
        (parserFor(extension) ?: throw ParseException("No parser for .$extension")).parse(data, limits)

    companion object {
        val DEFAULT: List<DocumentParser> = listOf(DocxParser(), XlsxParser(), PptxParser(), CsvParser(), HtmlParser())
    }
}

/** Collects output up to a character limit and remembers whether anything was cut. */
internal class TextSink(private val maxChars: Int) {
    private val out = StringBuilder()
    var truncated = false
        private set
    val full: Boolean get() = truncated

    fun line(text: String) {
        if (truncated) return
        if (out.length + text.length + 1 > maxChars) {
            truncated = true
            return
        }
        out.append(text).append('\n')
    }

    fun blank() = line("")

    fun result(): String = out.toString().trim()

    fun warnings(unit: String): List<String> =
        if (truncated) listOf("${ParsedDocument.TRUNCATED} $maxChars characters were indexed; the rest of this $unit was left out.") else emptyList()
}

// ---------- shared helpers ----------

/** Members of a zip whose name satisfies [wanted], unpacked into memory, each capped at [maxBytes]. */
internal fun unzip(data: ByteArray, maxBytes: Long, wanted: (String) -> Boolean): Map<String, ByteArray> {
    val out = LinkedHashMap<String, ByteArray>()
    try {
        ZipInputStream(ByteArrayInputStream(data)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory || !wanted(entry.name)) continue
                val buffer = java.io.ByteArrayOutputStream()
                val chunk = ByteArray(1 shl 15)
                while (true) {
                    val n = zip.read(chunk)
                    if (n < 0) break
                    buffer.write(chunk, 0, n)
                    if (buffer.size() > maxBytes) throw ParseException("A part of this file is too large to read safely")
                }
                out[entry.name] = buffer.toByteArray()
            }
        }
    } catch (e: ParseException) {
        throw e
    } catch (e: java.io.IOException) {
        throw ParseException("Not a valid Office file", e)
    }
    if (out.isEmpty()) throw ParseException("Not a valid Office file")
    return out
}

/** Streams [bytes] through a SAX [handler]. DTDs and external entities are off (XXE). */
internal fun sax(bytes: ByteArray, handler: DefaultHandler) {
    try {
        val factory = SAXParserFactory.newInstance()
        factory.isNamespaceAware = false
        for ((feature, value) in listOf(
            "http://apache.org/xml/features/disallow-doctype-decl" to true,
            "http://xml.org/sax/features/external-general-entities" to false,
            "http://xml.org/sax/features/external-parameter-entities" to false,
        )) {
            // Not every platform parser knows every feature; the entity resolver below covers the gap.
            try { factory.setFeature(feature, value) } catch (_: Exception) { }
        }
        val reader = factory.newSAXParser().xmlReader
        reader.contentHandler = handler
        reader.setEntityResolver { _, _ -> InputSource(StringReader("")) }
        reader.parse(InputSource(ByteArrayInputStream(bytes)))
    } catch (e: org.xml.sax.SAXException) {
        throw ParseException("The file's XML could not be read", e)
    }
}

internal fun Attributes.get(vararg names: String): String? {
    for (n in names) getValue(n)?.let { return it }
    return null
}

/** Letters of a cell reference ("BC12" -> 54), as a zero-based column number. */
internal fun columnIndex(ref: String): Int {
    var n = 0
    for (ch in ref) {
        if (!ch.isLetter()) break
        n = n * 26 + (ch.uppercaseChar() - 'A' + 1)
    }
    return n - 1
}

internal fun columnLetters(index: Int): String {
    var i = index
    val sb = StringBuilder()
    do {
        sb.append('A' + i % 26)
        i = i / 26 - 1
    } while (i >= 0)
    return sb.reverse().toString()
}

/**
 * One row as "Name=Alice; Amount=500": the column name next to every value, so a passage that holds a single row
 * still says what each number is. Empty cells are left out.
 */
internal fun labelled(cells: List<Pair<String, String>>): String =
    cells.filter { it.second.isNotBlank() }.joinToString("; ") { (name, value) -> if (name.isBlank()) value else "$name=$value" }

internal fun clean(text: String): String = text.replace(Regex("\\s+"), " ").trim()
