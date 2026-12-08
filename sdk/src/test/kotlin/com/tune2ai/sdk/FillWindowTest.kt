package com.tune2ai.sdk

import com.tune2ai.sdk.services.prompt.PromptTemplate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** A bigger window must mean more of the user's data reaches the model, not an emptier prompt. */
class FillWindowTest {
    private val modelFile = File.createTempFile("tiny", ".fake").apply { deleteOnExit() }

    private fun build() = Tune2AI.Builder.forTests(FakePlatform()).addBackend(FakeBackend())
        .addPromptTemplate(PromptTemplate("assistant", 1, "Be concise.")).defaultPromptTemplate("assistant")
        .contextInLatestMessage(true).build()

    /** Twenty statements, each in its own document, all answering "bank transactions in november". */
    private fun fill(ai: Tune2AI) = runBlocking {
        ai.privacy.redactSensitive = false
        repeat(20) { i ->
            ai.knowledge.add("d$i", "Bank SMS $i.txt",
                "Bank transaction in November: payment number $i of Rs ${100 + i} to merchant Shop$i on card ending 12$i. " +
                    List(12) { "Reference note $it for payment $i keeps the receipt and the merchant details on record." }.joinToString(" "))
        }
    }

    private fun delivered(ai: Tune2AI, window: Int): Int = runBlocking {
        ai.models.register(fakeModel(path = modelFile.path, contextLength = window))
        ai.previewContext("list my bank transactions in november", maxTokens = 512).included.count { it.startsWith("rag:") }
    }

    @Test
    fun aBiggerWindowGivesTheModelMoreOfTheMatchingData() {
        build().use { ai ->
            fill(ai)
            ai.knowledge.answerDetail = com.tune2ai.sdk.api.AnswerDetail.DETAILED
            ai.knowledge.fillContext = false
            val fixed = delivered(ai, 8192)
            assertTrue("fixed count is the setting plus two: $fixed", fixed <= 5)
            ai.models.removeBlocking("tiny")
            ai.knowledge.fillContext = true
            val filled = delivered(ai, 8192)
            assertTrue("filling the window should deliver more than $fixed, got $filled", filled > fixed)
        }
    }

    @Test
    fun theCountGrowsWithTheWindowAndStopsAtTheCap() {
        val counts = listOf(4096, 8192, 16384).map { window ->
            build().use { ai ->
                fill(ai)
                ai.knowledge.answerDetail = com.tune2ai.sdk.api.AnswerDetail.DETAILED
                delivered(ai, window)
            }
        }
        assertTrue("4K < 8K: $counts", counts[0] < counts[1])
        assertTrue("8K <= 16K: $counts", counts[1] <= counts[2])
        assertTrue("never more than the cap: $counts", counts.all { it <= 16 })
        assertEquals(counts, counts.sorted())
    }
}
