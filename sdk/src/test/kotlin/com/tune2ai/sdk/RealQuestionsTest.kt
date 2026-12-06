package com.tune2ai.sdk

import com.tune2ai.sdk.core.InMemoryStorage
import com.tune2ai.sdk.services.rag.RagEngine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Questions that failed on a real phone: a name spelt another way, a follow-up with "his", a long word with a wrong first letter. */
class RealQuestionsTest {
    private fun engine() = runBlocking {
        RagEngine(InMemoryStorage(), null).also { rag ->
            rag.add("offer", "Offer letter.pdf", "## Page 1\n\nOffer Letter\nDear Ravindranath Venkataraman,\nDesignation: AI Engineer\nWork Location: Vijayawada Office\nAnnual Cost to Company: INR 2,20,000 per annum")
            rag.add("market", "Market analysis.pdf", "## Page 8\n\nIndia market analysis. Growth of digital commerce across states.")
        }
    }

    private fun names(rag: RagEngine, q: String) = runBlocking { rag.retrieve(q, 3).map { it.sourceName } }

    @Test
    fun aNameSpeltAnotherWayStillFindsTheDocument() {
        // "Ravindranath" written as "Ravindranaath" (one letter more), inside a question with filler words.
        assertEquals(listOf("Offer letter.pdf"), names(engine(), "what do you know about ravindranaath"))
    }

    @Test
    fun aLongWordWithAWrongFirstLetterStillMatches() {
        assertEquals(listOf("Offer letter.pdf"), names(engine(), "Kavindranath venkataraman"))
    }

    @Test
    fun aFollowUpWithAPronounKeepsTheNameFromTheEarlierQuestion() {
        // The Context Manager joins the previous question with the follow-up; "his" must not dilute the match.
        assertEquals(listOf("Offer letter.pdf"), names(engine(), "Ravindranath\nwhat is his designation"))
    }

    @Test
    fun requestWordsDoNotCountAsSomethingToFind() {
        assertTrue(RagEngine.terms("show me his role").none { it in setOf("show", "his") })
    }
}
