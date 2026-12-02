package com.tune2ai.sdk

import com.tune2ai.sdk.core.InMemoryStorage
import com.tune2ai.sdk.services.ingest.CsvParser
import com.tune2ai.sdk.services.ingest.DocumentParsers
import com.tune2ai.sdk.services.ingest.DocxParser
import com.tune2ai.sdk.services.ingest.HtmlParser
import com.tune2ai.sdk.services.ingest.ParseException
import com.tune2ai.sdk.services.ingest.ParseLimits
import com.tune2ai.sdk.services.ingest.PptxParser
import com.tune2ai.sdk.services.ingest.XlsxParser
import com.tune2ai.sdk.services.rag.RagEngine
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Document parsers, on real zip packages built in memory (the same layout Office writes). */
class IngestTest {
    private fun zip(vararg parts: Pair<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z -> parts.forEach { (name, body) -> z.putNextEntry(ZipEntry(name)); z.write(body.toByteArray()); z.closeEntry() } }
        return out.toByteArray()
    }

    private fun cell(ref: String, value: String, type: String? = null, style: Int? = null) =
        "<c r=\"$ref\"" + (type?.let { " t=\"$it\"" } ?: "") + (style?.let { " s=\"$it\"" } ?: "") + "><v>$value</v></c>"

    private fun xlsx(sheet1Rows: String, sheet2Rows: String = "<row r=\"1\"><c r=\"A1\" t=\"inlineStr\"><is><t>Note</t></is></c></row>"): ByteArray = zip(
        "xl/workbook.xml" to "<workbook><sheets><sheet name=\"Sales\" sheetId=\"1\" r:id=\"rId1\"/><sheet name=\"Notes &amp; Terms\" sheetId=\"2\" r:id=\"rId2\"/></sheets></workbook>",
        "xl/_rels/workbook.xml.rels" to "<Relationships><Relationship Id=\"rId1\" Target=\"worksheets/sheet1.xml\"/><Relationship Id=\"rId2\" Target=\"/xl/worksheets/sheet2.xml\"/></Relationships>",
        "xl/sharedStrings.xml" to "<sst><si><t>Region</t></si><si><t>Quarter</t></si><si><t>Revenue</t></si><si><t>Closed</t></si><si><t>North</t></si><si><t>Q1</t></si><si><r><t>Sou</t></r><r><t>th</t></r><rPh><t>ignored</t></rPh></si></sst>",
        "xl/styles.xml" to "<styleSheet><numFmts><numFmt numFmtId=\"164\" formatCode=\"dd/mm/yyyy\"/></numFmts><cellXfs><xf numFmtId=\"0\"/><xf numFmtId=\"14\"/><xf numFmtId=\"164\"/></cellXfs></styleSheet>",
        "xl/worksheets/sheet1.xml" to "<worksheet><sheetData>$sheet1Rows</sheetData></worksheet>",
        "xl/worksheets/sheet2.xml" to "<worksheet><sheetData>$sheet2Rows</sheetData></worksheet>",
    )

    private val salesRows =
        "<row r=\"1\">" + cell("A1", "0", "s") + cell("B1", "1", "s") + cell("C1", "2", "s") + cell("D1", "3", "s") + "</row>" +
            "<row r=\"2\">" + cell("A2", "4", "s") + cell("B2", "5", "s") + cell("C2", "120000.50") + cell("D2", "45000", style = 1) + "</row>" +
            "<row r=\"3\">" + cell("A3", "6", "s") + cell("B3", "5", "s") + cell("C3", "98000") + cell("D3", "45001", style = 2) + "</row>"

    @Test
    fun xlsxKeepsSheetsRowsColumnsAndConvertsDates() {
        val doc = XlsxParser().parse(xlsx(salesRows))
        assertEquals(2, doc.units)
        assertTrue(doc.text.contains("## Sheet: Sales (rows 2–3)"))
        assertTrue(doc.text.contains("Columns: Region, Quarter, Revenue, Closed"))
        assertTrue(doc.text.contains("Row 2: Region=North; Quarter=Q1; Revenue=120000.5; Closed=2023-03-15"))
        // Rich-text runs are joined, phonetic hints left out, and a custom dd/mm/yyyy format is a date too.
        assertTrue(doc.text.contains("Row 3: Region=South; Quarter=Q1; Revenue=98000; Closed=2023-03-16"))
        assertTrue(doc.text.contains("## Sheet: Notes & Terms"))
    }

    @Test
    fun aSheetIsSplitIntoRowBlocksThatNameTheirRows() {
        val rows = "<row r=\"1\">" + cell("A1", "0", "s") + cell("B1", "2", "s") + "</row>" +
            (2..91).joinToString("") { "<row r=\"$it\">" + cell("A$it", "4", "s") + cell("B$it", "$it") + "</row>" }
        val text = XlsxParser().parse(xlsx(rows)).text
        assertTrue(text.contains("## Sheet: Sales (rows 2–41)"))
        assertTrue(text.contains("## Sheet: Sales (rows 42–81)"))
        assertTrue(text.contains("## Sheet: Sales (rows 82–91)"))
    }

    @Test
    fun searchFindsTheRowAndCitesTheSheet() = runTest {
        val rag = RagEngine(InMemoryStorage(), null)
        rag.add("sales.xlsx", "sales.xlsx", XlsxParser().parse(xlsx(salesRows)).text)
        val hit = rag.retrieve("what was the Revenue for South in Q1", limit = 2).first()
        assertTrue(hit.text.contains("Revenue=98000"))
        assertTrue(hit.section.orEmpty().startsWith("Sheet: Sales"))
    }

    private val wordStyles = "<w:styles><w:style w:styleId=\"Kop1\"><w:name w:val=\"heading 1\"/></w:style><w:style w:styleId=\"Heading2\"><w:name w:val=\"heading 2\"/></w:style></w:styles>"
    private fun para(text: String, style: String? = null, list: Boolean = false) =
        "<w:p><w:pPr>" + (style?.let { "<w:pStyle w:val=\"$it\"/>" } ?: "") + (if (list) "<w:numPr/>" else "") + "</w:pPr><w:r><w:t>$text</w:t></w:r></w:p>"

    @Test
    fun docxKeepsHeadingsListsAndTableColumns() {
        val body = "<w:document><w:body>" + para("Vendor Contract", "Kop1") + para("Termination", "Heading2") +
            para("Notice is <b>60 days".replace("<b>", "")) + para("Pay on time", list = true) +
            "<w:tbl><w:tr><w:tc>${para("Plan")}</w:tc><w:tc>${para("Price")}</w:tc></w:tr>" +
            "<w:tr><w:tc>${para("Pro")}</w:tc><w:tc>${para("99")}</w:tc></w:tr></w:tbl></w:body></w:document>"
        val doc = DocxParser().parse(zip("word/document.xml" to body, "word/styles.xml" to wordStyles))
        assertTrue(doc.text.contains("# Vendor Contract"))
        assertTrue(doc.text.contains("## Termination"))
        assertTrue(doc.text.contains("- Pay on time"))
        assertTrue(doc.text.contains("Table columns: Plan, Price"))
        assertTrue(doc.text.contains("Row 2: Plan=Pro; Price=99"))
        assertEquals(2, doc.units)
    }

    @Test
    fun pptxReadsSlidesInNumericOrderWithTitlesTablesAndNotes() {
        fun slide(title: String, body: String) = "<p:sld><p:sp><p:nvSpPr><p:nvPr><p:ph type=\"title\"/></p:nvPr></p:nvSpPr><p:txBody><a:p><a:r><a:t>$title</a:t></a:r></a:p></p:txBody></p:sp>" +
            "<p:sp><p:txBody><a:p><a:r><a:t>$body</a:t></a:r></a:p></p:txBody></p:sp></p:sld>"
        val table = "<p:sld><p:sp><p:nvSpPr><p:nvPr><p:ph type=\"title\"/></p:nvPr></p:nvSpPr><p:txBody><a:p><a:r><a:t>Pricing</a:t></a:r></a:p></p:txBody></p:sp>" +
            "<a:tbl><a:tr><a:tc><a:p><a:r><a:t>Tier</a:t></a:r></a:p></a:tc><a:tc><a:p><a:r><a:t>Cost</a:t></a:r></a:p></a:tc></a:tr>" +
            "<a:tr><a:tc><a:p><a:r><a:t>Gold</a:t></a:r></a:p></a:tc><a:tc><a:p><a:r><a:t>500</a:t></a:r></a:p></a:tc></a:tr></a:tbl></p:sld>"
        val deck = zip(
            "ppt/slides/slide10.xml" to table,
            "ppt/slides/slide2.xml" to slide("Roadmap", "Launch in May"),
            "ppt/slides/slide1.xml" to slide("Intro", "Welcome"),
            "ppt/slides/_rels/slide2.xml.rels" to "<Relationships><Relationship Id=\"r1\" Target=\"../notesSlides/notesSlide7.xml\"/></Relationships>",
            "ppt/notesSlides/notesSlide7.xml" to "<p:notes><p:sp><p:txBody><a:p><a:r><a:t>Mention the audit delay</a:t></a:r></a:p></p:txBody></p:sp></p:notes>",
        )
        val doc = PptxParser().parse(deck)
        val order = Regex("## Slide (\\d+)").findAll(doc.text).map { it.groupValues[1] }.toList()
        assertEquals(listOf("1", "2", "10"), order)
        assertTrue(doc.text.contains("## Slide 2: Roadmap"))
        assertTrue(doc.text.contains("Launch in May"))
        assertTrue(doc.text.contains("Speaker notes: Mention the audit delay"))
        assertTrue(doc.text.contains("Tier=Gold; Cost=500") || doc.text.contains("Tier=Gold"))
    }

    @Test
    fun csvHandlesQuotesMultilineFieldsAndOtherDelimiters() {
        val csv = "Name;Note;Amount\nAsha;\"said \"\"yes\"\", twice\";500\nRavi;\"line one\nline two\";700\n"
        val text = CsvParser().parse(csv.toByteArray()).text
        assertTrue(text.contains("Columns: Name, Note, Amount"))
        assertTrue(text.contains("Row 2: Name=Asha; Note=said \"yes\", twice; Amount=500"))
        assertTrue(text.contains("Row 3: Name=Ravi; Note=line one\nline two; Amount=700"))
        assertTrue(text.contains("## Rows 2–3"))
    }

    @Test
    fun htmlBecomesHeadingsAndTableRowsWithoutScripts() {
        val html = "<html><head><title>x</title></head><body><script>var secret=1</script><h1>Policy &amp; Rules</h1><p>Notice &#8211; 30&nbsp;days</p>" +
            "<table><tr><th>Plan</th><th>Fee</th></tr><tr><td>Basic</td><td>10</td></tr></table></body></html>"
        val text = HtmlParser().parse(html.toByteArray()).text
        assertTrue(text.contains("# Policy & Rules"))
        assertTrue(text.contains("Notice – 30 days"))
        assertTrue(text.contains("Basic | 10"))
        assertFalse(text.contains("secret"))
    }

    @Test
    fun aLongDocumentIsCutWithAWarningNotSilently() {
        val rows = "<row r=\"1\">" + cell("A1", "0", "s") + cell("B1", "2", "s") + "</row>" + (2..400).joinToString("") { "<row r=\"$it\">" + cell("A$it", "4", "s") + cell("B$it", "$it") + "</row>" }
        val doc = XlsxParser().parse(xlsx(rows), ParseLimits(maxChars = 3_000))
        assertTrue(doc.truncated)
        assertTrue(doc.warnings.single().contains("3000"))
        assertTrue(doc.text.length <= 3_000)
    }

    @Test
    fun brokenOrHostileFilesAreRefusedNotTrusted() {
        try { XlsxParser().parse("not a zip".toByteArray()); fail() } catch (_: ParseException) { }
        try { DocxParser().parse(zip("other.txt" to "x")); fail() } catch (_: ParseException) { }
        val huge = zip("word/document.xml" to "<w:document>" + "a".repeat(200_000) + "</w:document>")
        try { DocxParser().parse(huge, ParseLimits(maxEntryBytes = 1_000)); fail() } catch (_: ParseException) { }
        // An external entity (XXE) must not be read.
        val xxe = "<?xml version=\"1.0\"?><!DOCTYPE d [<!ENTITY x SYSTEM \"file:///etc/passwd\">]><w:document><w:body><w:p><w:r><w:t>&x;</w:t></w:r></w:p></w:body></w:document>"
        val result = runCatching { DocxParser().parse(zip("word/document.xml" to xxe)) }
        assertTrue(result.isFailure || !result.getOrThrow().text.contains("root:"))
    }

    @Test
    fun parsersAreFoundByExtension() {
        val parsers = DocumentParsers()
        listOf("docx", "XLSX", "pptx", "csv", "htm").forEach { assertTrue(it, parsers.supports(it)) }
        assertFalse(parsers.supports("pdf"))
        assertFalse(parsers.supports("doc"))
    }
}
