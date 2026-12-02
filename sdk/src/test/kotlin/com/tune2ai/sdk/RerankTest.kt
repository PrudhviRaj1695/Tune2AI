package com.tune2ai.sdk

import com.tune2ai.sdk.api.Task
import com.tune2ai.sdk.api.Tune2AIException
import com.tune2ai.sdk.core.InMemoryStorage
import com.tune2ai.sdk.core.Router
import com.tune2ai.sdk.services.rag.RagContextSource
import com.tune2ai.sdk.services.rag.RagEngine
import com.tune2ai.sdk.services.rerank.RerankService
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RerankTest {
    private val rerankerModel = fakeModel("reranker", memoryGb = 0.1, contextLength = 1024, tasks = setOf(Task.RERANK))

    /** An engine with keyword search and a reranking model backed by [backend]. */
    private suspend fun TestScope.engine(backend: FakeBackend, register: Boolean = true): RagEngine {
        val manager = modelManager(backend)
        if (register) manager.register(rerankerModel)
        return RagEngine(InMemoryStorage(), null, reranker = RerankService(manager, Router(manager)))
    }

    // Keyword search ranks the stuffed decoy first: it repeats the question's words. Only the other passage answers.
    private suspend fun RagEngine.addContracts() {
        add("decoy", "Contract template", "The termination notice period clause: termination notice period, termination notice period, notice period for termination. See the legal team for the notice period.")
        add("answer", "Vendor Contract Acme", "Either side may end the agreement: the termination notice is 60 days in writing.")
        add("other", "Holiday Calendar", "Company holidays: Diwali on Nov 8 and Christmas on Dec 25.")
    }

    @Test
    fun theRerankerPutsThePassageThatAnswersFirstAndDropsIrrelevantOnes() = runTest {
        val backend = FakeBackend()
        backend.rerankOverride = { _, passages -> passages.map { if ("60 days" in it) 7f else -8f } }
        val rag = engine(backend)
        rag.addContracts()

        val hits = rag.retrieve("how long is the termination notice period", limit = 3)
        assertEquals("answer", hits.first().sourceId)
        assertTrue(hits.first().byReranker)
        assertTrue("a passage the model calls irrelevant is dropped", hits.none { it.sourceId == "decoy" })

        // Same documents, no reranker: the decoy wins on keywords alone.
        val plain = RagEngine(InMemoryStorage(), null).also { it.addContracts() }
        assertEquals("decoy", plain.retrieve("how long is the termination notice period", limit = 3).first().sourceId)
    }

    @Test
    fun whenEverythingIsIrrelevantNothingIsReturnedSoDocumentsOnlyCanSaySo() = runTest {
        val backend = FakeBackend()
        backend.rerankOverride = { _, passages -> passages.map { -9f } }
        val rag = engine(backend)
        rag.addContracts()
        assertTrue(rag.retrieve("how long is the termination notice period").isEmpty())

        val strict = RagContextSource(rag, documentsOnly = { true })
        val none = strict.fetch("how long is the termination notice period", fakeModel())
        assertTrue(strict.render(none).contains("could not find"))
    }

    @Test
    fun aFailingRerankerLeavesSearchResultsAsTheyWere() = runTest {
        val backend = FakeBackend()
        backend.rerankOverride = { _, _ -> throw Tune2AIException.BackendFailure("model crashed") }
        val rag = engine(backend)
        rag.addContracts()
        val hits = rag.retrieve("how long is the termination notice period", limit = 3)
        assertEquals("decoy", hits.first().sourceId)
        assertFalse(hits.any { it.byReranker })
    }

    @Test
    fun noRerankerOrSwitchedOffMeansNoRerankingAndNoCalls() = runTest {
        val backend = FakeBackend()
        val without = engine(backend, register = false)
        without.addContracts()
        assertTrue(without.retrieve("termination notice period").isNotEmpty())
        assertEquals(0, backend.rerankCalls)

        val off = engine(backend)
        off.rerank = false
        off.addContracts()
        off.retrieve("termination notice period")
        assertEquals(0, backend.rerankCalls)
        assertEquals(null, off.rerankModel())
    }

    @Test
    fun theRerankerSeesMoreCandidatesThanAreReturned() = runTest {
        val backend = FakeBackend()
        var seen = 0
        backend.rerankOverride = { _, passages -> seen = passages.size; passages.map { 1f } }
        val rag = engine(backend)
        (1..9).forEach { rag.add("d$it", "Doc $it", "Quarterly report $it mentions the budget review for team $it.") }
        val hits = rag.retrieve("budget review report", limit = 3)
        assertEquals(3, hits.size)
        assertTrue("only $seen candidates reached the reranker", seen > 3)
    }

    @Test
    fun aWrongNumberOfScoresIsABackendFailure() = runTest {
        val backend = FakeBackend()
        backend.rerankOverride = { _, passages -> passages.drop(1).map { 1f } }
        val manager = modelManager(backend)
        manager.register(rerankerModel)
        val service = RerankService(manager, Router(manager))
        assertTrue(service.isAvailable())
        assertEquals("reranker", service.modelId())
        assertThrows(Tune2AIException.BackendFailure::class.java) { kotlinx.coroutines.runBlocking { service.rerank("q", listOf("a", "b")) } }
        assertEquals(emptyList<Float>(), service.rerank("q", emptyList()))
    }
}
