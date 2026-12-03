package com.tune2ai.sdk

import com.tune2ai.sdk.core.InMemoryStorage
import com.tune2ai.sdk.services.rag.RagEngine
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Retrieval on the questions people actually type: misspelt words, invoice and ticket numbers, quoted phrases,
 * and documents that differ only by name. Keyword search only (the test embedder has no meaning); what embeddings
 * add is measured on a real model with KnowledgeApi.evaluate.
 */
class RetrievalTuningTest {
    private val invoices = (2040..2049).associate { n ->
        "Invoice INV-$n" to "Invoice INV-$n for services rendered. Customer: Northwind Traders. Total amount due: ${n * 3} USD. Payment due within 30 days of the invoice date."
    }
    private val contracts = linkedMapOf(
        "Contract A.pdf" to "Master services agreement. Termination notice is 60 days. Governing law is India.",
        "Contract B.pdf" to "Master services agreement. Termination notice is 30 days. Governing law is Singapore.",
        "Leave Policy" to "Annual leave: every employee gets 24 days of paid leave per year. Sick leave is 10 days.",
        "Expense Policy" to "Meals are reimbursed up to 1500 per day. Receipts are due within 30 days.",
        "Security Runbook" to "Rotate API keys every 90 days. The incident hotline is 4400. Report a lost laptop within one hour.",
        "Safe Procedure" to "To open the vault, use the safe code held by the duty manager. The master key is kept elsewhere.",
        "Facilities Memo" to "The safe in the server room is checked weekly. The code to the safe is never written down.",
    )

    private suspend fun engine(): RagEngine {
        val rag = RagEngine(InMemoryStorage(), null)
        (invoices + contracts).forEach { (name, text) -> rag.add(name, name, text) }
        return rag
    }

    private suspend fun first(rag: RagEngine, q: String) = rag.retrieveAll(q, limit = 3).firstOrNull()?.sourceName

    @Test
    fun misspeltWordsStillFindTheDocument() = runTest {
        val rag = engine()
        // Every distinctive word is misspelt, so nothing matches exactly.
        assertEquals("Leave Policy", first(rag, "anual"))
        assertEquals("Security Runbook", first(rag, "incidnt hotlin"))
        assertTrue(first(rag, "terminaton notise")!!.startsWith("Contract"))
        // Numbers and short words are never "corrected" into something else.
        assertEquals(emptyList<String>(), rag.retrieveAll("zebra quokka", limit = 3).map { it.sourceName })
    }

    @Test
    fun anIdentifierMatchesThatExactDocumentAmongLookAlikes() = runTest {
        val rag = engine()
        assertEquals("Invoice INV-2043", first(rag, "what is the total amount due on INV-2043"))
        assertEquals("Invoice INV-2047", first(rag, "inv 2047 amount"))
        assertEquals("Invoice INV-2040", first(rag, "invoice INV-2040"))
    }

    @Test
    fun aQuotedPhraseMustAppearExactly() = runTest {
        val rag = engine()
        // Both the procedure and the memo mention a safe; only one says "safe code".
        assertEquals("Safe Procedure", first(rag, "who holds the \"safe code\""))
        val hits = rag.retrieveAll("\"safe code\"", limit = 3)
        assertEquals(listOf("Safe Procedure"), hits.map { it.sourceName })
    }

    @Test
    fun aNamedDocumentIsPreferredOverOtherDocumentsWithTheSameWording() = runTest {
        val rag = engine()
        assertEquals("Contract B.pdf", first(rag, "termination notice in Contract B"))
        assertEquals("Contract A.pdf", first(rag, "what does contract A say about governing law"))
        assertEquals("Contract B.pdf", first(rag, "Contract B.pdf governing law"))
    }

    @Test
    fun aNumberInTheQuestionMatchesTheLiteralFigure() = runTest {
        val rag = engine()
        assertEquals("Security Runbook", first(rag, "who do I call on 4400"))
        assertEquals("Expense Policy", first(rag, "what is the 1500 limit for"))
    }
}
