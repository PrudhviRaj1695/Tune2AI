package com.tune2ai.sdk

import com.tune2ai.sdk.api.AnswerDetail
import com.tune2ai.sdk.api.ChatMessage
import com.tune2ai.sdk.api.KnowledgeApi
import com.tune2ai.sdk.api.RequestOptions
import com.tune2ai.sdk.api.RetrievalCase
import com.tune2ai.sdk.core.InMemoryStorage
import com.tune2ai.sdk.services.context.ContextManager
import com.tune2ai.sdk.services.context.ContextItem
import com.tune2ai.sdk.services.context.ContextSource
import com.tune2ai.sdk.services.prompt.PromptManager
import com.tune2ai.sdk.services.rag.RagContextSource
import com.tune2ai.sdk.services.rag.RagEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Retrieval accuracy on company-style documents, including the confusable ones real folders are full of. */
class RagAccuracyTest {
    // Keyword search only: the test embedder's vectors carry no meaning, so they would only add noise here.
    // What embeddings add (matching "daily" to "per day") is measured on a real model with KnowledgeApi.evaluate.
    private suspend fun TestScope.engine(): RagEngine = RagEngine(InMemoryStorage(), null)

    private val corpus = linkedMapOf(
        "Leave Policy" to "Annual leave: every employee gets 24 days of paid leave per year. Up to 5 days can be carried over to the next year. Sick leave is 10 days and needs a doctor's note after 2 days.",
        "Expense Policy" to "Meals are reimbursed up to 1500 per day. Travel above 20000 needs approval from the VP. Submit receipts within 30 days of the trip, or the claim is rejected.",
        "Security Runbook" to "Rotate API keys every 90 days. The incident hotline is 4400. Report a lost laptop to security within one hour. Use the VPN on all public networks.",
        "Vendor Contract Acme" to "Acme supply agreement. Termination notice is 60 days. Payment terms are net 45. The SLA guarantees 99.9 percent uptime, with credits below that.",
        "Vendor Contract Globex" to "Globex supply agreement. Termination notice is 30 days. Payment terms are net 30. The SLA guarantees 99.5 percent uptime, with credits below that.",
        "Onboarding Checklist" to "Day one: laptop and accounts. New joiners must complete security training within 7 days. Meet your buddy in the first week.",
        "Q3 Meeting Notes" to "Decisions: migrate billing to the new provider by October 12. Hire two support engineers. Review the vendor contracts next quarter.",
        "Q4 Meeting Notes" to "Decisions: postpone the billing migration to January because of the audit. Freeze new vendor contracts until then.",
        "Holiday Calendar" to "Company holidays: Diwali on Nov 8, Christmas on Dec 25, Republic Day on Jan 26.",
    )

    private val cases = listOf(
        RetrievalCase("How many days of annual leave do we get?", "Leave Policy", "24 days"),
        RetrievalCase("What is the meal limit per day?", "Expense Policy", "1500"),
        RetrievalCase("How often do we rotate API keys?", "Security Runbook", "90 days"),
        RetrievalCase("What is the termination notice for Acme?", "Vendor Contract Acme", "60 days"),
        RetrievalCase("termination notice period for Globex", "Vendor Contract Globex", "30 days"),
        RetrievalCase("What are the payment terms in the Globex contract?", "Vendor Contract Globex", "net 30"),
        RetrievalCase("When is the billing migration planned now?", "Q4 Meeting Notes", "January"),
        RetrievalCase("Who approves travel above 20000?", "Expense Policy", "VP"),
        RetrievalCase("What uptime does the Acme SLA guarantee?", "Vendor Contract Acme", "99.9"),
        RetrievalCase("security training deadline for new joiners", "Onboarding Checklist", "7 days"),
        RetrievalCase("what is the incident hotline number", "Security Runbook", "4400"),
        RetrievalCase("when is the Diwali holiday", "Holiday Calendar", "Nov 8"),
    )

    @Test
    fun searchFindsTheRightPassageInConfusableCompanyDocuments() = runTest {
        val rag = engine()
        corpus.forEach { (name, text) -> rag.add(name, name, text) }
        val api = KnowledgeApi(rag, CompletableDeferred(Unit))
        val report = api.evaluate(cases, k = 3)

        assertTrue("$report; missed ${report.misses.map { it.question }}", report.hitRate >= 0.99f)
        assertTrue("$report", report.mrr >= 0.9f)
        // The two contracts say almost the same thing with different numbers: each question must reach its own.
        assertEquals(1, report.results[3].rank)
        assertEquals(1, report.results[4].rank)
        assertEquals(1, report.results[5].rank)
    }

    @Test
    fun theSameTextSavedTwiceIsReturnedOnce() = runTest {
        val rag = engine()
        rag.add("a", "Leave Policy", corpus.getValue("Leave Policy"))
        rag.add("b", "Leave Policy (copy)", corpus.getValue("Leave Policy"))
        rag.add("c", "Expense Policy", corpus.getValue("Expense Policy"))
        val hits = rag.retrieve("annual leave days carry over", limit = 3)
        assertEquals(1, hits.count { "24 days" in it.text })
    }

    @Test
    fun wordsThatAppearTogetherBeatWordsScatteredAcrossAPassage() = runTest {
        val rag = engine()
        rag.add("scattered", "Facilities", "Code review is part of the job. The old safe was moved last year. Keep the code clean and the office safe. Safe. Review. Code. All three matter to us.")
        rag.add("exact", "Reception", "The safe code is 4471. It changes every month.")
        assertEquals("exact", rag.retrieve("what is the safe code", limit = 2).first().sourceId)
    }

    @Test
    fun singleDigitsAreSearchTerms() = runTest {
        val rag = engine()
        rag.add("a", "Handbook A", "Section 5 explains how to request a laptop replacement.")
        rag.add("b", "Handbook B", "Section 7 explains how to book a meeting room.")
        assertEquals("a", rag.retrieve("what does section 5 say", limit = 2).first().sourceId)
    }

    @Test
    fun documentsOnlyTellsTheModelWhenNothingMatches() = runTest {
        val rag = engine()
        rag.add("Leave Policy", "Leave Policy", corpus.getValue("Leave Policy"))
        val model = fakeModel()
        val strict = RagContextSource(rag, documentsOnly = { true })
        val none = strict.fetch("what is the refund policy for enterprise customers", model)
        assertEquals(1, none.size)
        assertTrue(strict.render(none).contains("could not find"))
        // Small talk is not a question about the documents; and the default stays silent.
        assertTrue(strict.fetch("thanks", model).isEmpty())
        assertTrue(RagContextSource(rag).fetch("what is the refund policy for enterprise customers", model).isEmpty())
        // With a match, the answer-only rule is spelled out.
        val found = strict.fetch("how many days of annual leave", model)
        assertTrue(strict.render(found).contains("Answer only from these passages"))
        assertTrue(strict.render(found).contains("never add up, estimate, convert or round"))
    }

    @Test
    fun aQuestionAboutTwoThingsFindsBothAnswers() = runTest {
        val rag = engine()
        corpus.forEach { (name, text) -> rag.add(name, name, text) }
        val question = "What is the annual leave allowance and when must expense receipts be submitted?"
        assertEquals(2, rag.subQuestions(question).size)
        // Short questions are one idea and are never split.
        assertTrue(rag.subQuestions("annual leave and sick leave").isEmpty())
        val names = rag.retrieveAll(question, limit = 2).map { it.sourceName }
        assertTrue("Leave Policy" in names)
        assertTrue("Expense Policy" in names)
    }

    @Test
    fun partsOfAQuestionNeverRepeatAPassage() = runTest {
        val rag = engine()
        corpus.forEach { (name, text) -> rag.add(name, name, text) }
        val hits = rag.retrieveAll("What is the termination notice period and the payment terms in the Acme contract?", limit = 3)
        assertEquals(hits.size, hits.map { it.sourceId to it.index }.distinct().size)
        assertEquals("Vendor Contract Acme", hits.first().sourceName)
    }

    @Test
    fun answerDetailChangesTheInstructionAndTheNumberOfPassages() = runTest {
        val rag = engine()
        corpus.forEach { (name, text) -> rag.add(name, name, text) }
        val model = fakeModel()
        val question = "what are the rules about leave"
        fun render(detail: AnswerDetail): String {
            val source = RagContextSource(rag, limit = { 1 }, detail = { detail })
            return runBlocking { source.render(source.fetch(question, model)) }
        }
        assertTrue(render(AnswerDetail.BRIEF).contains("sentence or two"))
        assertTrue(render(AnswerDetail.BALANCED).contains("key supporting details"))
        assertTrue(render(AnswerDetail.DETAILED).contains("every relevant point"))
        // Every level asks for the same layout: a bold Answer line, bullet Details, and no model-written Sources.
        AnswerDetail.values().forEach { d ->
            val text = render(d)
            assertTrue(text.contains("**Answer:**") && text.contains("**Details**") && text.contains("do not write a Sources section"))
        }
        assertEquals(AnswerDetail.DETAILED, AnswerDetail.of(null))
        assertEquals(AnswerDetail.BRIEF, AnswerDetail.of("brief"))
    }

    @Test
    fun aTightBudgetKeepsTheSentencesThatAnswerNotTheStartOfThePassage() = runTest {
        val filler = (1..14).joinToString(" ") { "General remark number $it about the office and its many routines." }
        val passage = ContextItem("p", "[1] Handbook › Facilities\n$filler The server room door code is 4471 and it changes monthly. " + filler)
        val source = object : ContextSource {
            override val name = "rag"
            override suspend fun fetch(query: String, model: com.tune2ai.sdk.api.ModelDescriptor) = listOf(passage)
        }
        val context = ContextManager(PromptManager(), sources = listOf(source), countTokens = { it.length / 4 }, contextBudgetTokens = 160)
        val result = context.assemble(listOf(ChatMessage.user("what is the server room door code")), fakeModel(), RequestOptions(maxTokens = 64))
        val system = result.messages.first().content
        assertTrue("the answer is kept: $system", "door code is 4471" in system)
        assertTrue("the label is kept", "[1] Handbook › Facilities" in system)
        assertTrue("and the cut is marked", "…" in system)
    }
}
