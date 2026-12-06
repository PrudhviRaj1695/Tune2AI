package com.tune2ai.sdk

import com.tune2ai.sdk.api.ContextCase
import com.tune2ai.sdk.services.prompt.PromptTemplate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Measuring what actually reaches the model: found by search vs still there after fitting the window. */
class ContextEvalTest {
    private val modelFile = File.createTempFile("tiny", ".fake").apply { deleteOnExit() }

    private fun build() = Tune2AI.Builder.forTests(FakePlatform()).addBackend(FakeBackend())
        .addPromptTemplate(PromptTemplate("assistant", 1, "Be concise."))
        .defaultPromptTemplate("assistant")
        .contextInLatestMessage(true)
        .build()

    @Test
    fun aFactInTheDocumentsIsFoundAndGivenToTheModel() = runBlocking {
        build().use { ai ->
            ai.models.register(fakeModel(path = modelFile.path))
            ai.knowledge.add("leave", "Leave Policy.md", "# Leave\n\nEmployees get 24 days of annual leave. Carry-over is capped at 5 days.")
            val report = ai.evaluateContext(listOf(
                ContextCase("how many days of annual leave do I get", listOf("24 days")),
                ContextCase("what is the notice period", listOf("90 days")), // not in any document
            ))
            assertTrue(report.results[0].retrieved && report.results[0].delivered)
            assertFalse(report.results[1].retrieved || report.results[1].delivered)
            assertEquals(0.5f, report.deliveredRate, 0.001f)
            assertEquals(1, report.missedBySearch.size)
        }
    }

    @Test
    fun aSmallWindowLosesFactsThatSearchFound() = runBlocking {
        build().use { ai ->
            // A window this small leaves almost no room for passages after the reply and prompt are reserved.
            ai.models.register(fakeModel(path = modelFile.path, contextLength = 700))
            val filler = (1..30).joinToString(" ") { "General remark number $it about the office and its many routines." }
            ai.knowledge.add("handbook", "Handbook.md", "# Facilities\n\n$filler The server room door code is 4471 and it changes monthly. $filler")
            val report = ai.evaluateContext(listOf(ContextCase("what is the server room door code", listOf("4471"))), maxTokens = 128)
            assertTrue("search should find it", report.results.single().retrieved)
            val preview = ai.previewContext("what is the server room door code", maxTokens = 128)
            assertEquals(700, preview.contextLength)
            assertTrue(preview.tokens <= 700)
        }
    }

    @Test
    fun previewShowsWhatTheModelWouldRead() = runBlocking {
        build().use { ai ->
            ai.models.register(fakeModel(path = modelFile.path))
            ai.knowledge.add("n", "Notes.md", "The flight leaves Friday at 07:40 from Terminal 2.")
            val preview = ai.previewContext("when does the flight leave")
            assertTrue(preview.text.contains("07:40"))
            assertTrue(preview.included.any { it.startsWith("rag:") })
        }
    }

    @Test
    fun moreDetailAndABiggerWindowLetMorePassagesReachTheModel() = runBlocking {
        suspend fun delivered(contextLength: Int, detail: com.tune2ai.sdk.api.AnswerDetail): Int {
            build().use { ai ->
                ai.models.register(fakeModel(path = modelFile.path, contextLength = contextLength))
                ai.knowledge.answerDetail = detail
                repeat(10) { d ->
                    val text = "# Refund policy part $d\n\n" + (1..30).joinToString(" ") { s -> "Section $d.$s of the refund policy says customers may request a refund within ${d * 10 + s} days when the item is unused." }
                    ai.knowledge.add("d$d", "Policy$d.md", text)
                }
                return ai.previewContext("what is the refund policy and how many days do customers have", maxTokens = 768)
                    .included.count { it.startsWith("rag:") }
            }
        }
        val brief4k = delivered(4096, com.tune2ai.sdk.api.AnswerDetail.BRIEF)
        val detailed4k = delivered(4096, com.tune2ai.sdk.api.AnswerDetail.DETAILED)
        val detailed8k = delivered(8192, com.tune2ai.sdk.api.AnswerDetail.DETAILED)
        assertTrue("detailed ($detailed4k) should give more than brief ($brief4k)", detailed4k > brief4k)
        assertTrue("a bigger window ($detailed8k) should give more than 4k ($detailed4k)", detailed8k > detailed4k)
    }
}
