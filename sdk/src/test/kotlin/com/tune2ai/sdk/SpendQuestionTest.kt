package com.tune2ai.sdk

import com.tune2ai.sdk.services.prompt.PromptTemplate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.time.format.TextStyle
import java.util.Locale

/** "How much did I spend last month" must reach the monthly bank summary, not a document that only mentions costs. */
class SpendQuestionTest {
    private val modelFile = File.createTempFile("tiny", ".fake").apply { deleteOnExit() }

    @Test
    fun aQuestionAboutLastMonthsSpendingFindsThatMonthsBankSummary() {
        val last = LocalDate.now().withDayOfMonth(1).minusMonths(1)
        val name = "${last.month.getDisplayName(TextStyle.FULL, Locale.ENGLISH)} ${last.year}"
        Tune2AI.Builder.forTests(FakePlatform()).addBackend(FakeBackend())
            .addPromptTemplate(PromptTemplate("assistant", 1, "Be concise.")).defaultPromptTemplate("assistant")
            .contextInLatestMessage(true).build().use { ai ->
                runBlocking {
                    ai.privacy.redactSensitive = false
                    ai.models.register(fakeModel(path = modelFile.path, contextLength = 8192))
                    ai.knowledge.add("conn:sms-txn:x", "Bank SMS transactions: $name",
                        "# Bank SMS transactions: $name\n\nTotal spent in $name: Rs 4,471.00 across 6 transactions")
                    ai.knowledge.add("play", "Interview playbook.docx",
                        "Cost control: how much did the nightly RAGAS evaluation runs cost? About $100 of LLM calls each month, so sample, don't census.")
                    val ctx = ai.previewContext("how much did i spend last month", maxTokens = 512)
                    assertEquals("rag:Bank SMS transactions: $name#1", ctx.included.first { it.startsWith("rag:") })
                }
            }
    }
}
