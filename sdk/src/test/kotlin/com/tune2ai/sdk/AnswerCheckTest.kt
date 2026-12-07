package com.tune2ai.sdk

import com.tune2ai.sdk.services.verify.AnswerCheck
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import com.tune2ai.sdk.services.prompt.PromptTemplate
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import java.io.File

class AnswerCheckTest {
    private val evidence = """
        [1] Bank SMS transactions: November 2026
        Total spent in November 2026: Rs 1,090.00 across 3 transactions
        - 06 Nov 2026 · spent Rs 706.00 · GROCERYSHOP · account 8185
        - 07 Nov 2026 · spent Rs 90.00 · TollPlazaOne
        [2] Offer letter.pdf
        Dear Ravindranath Venkataraman, Designation: AI Engineer. Joining date 15-01-2025. CTC 12,00,000 per annum.
    """.trimIndent()

    @Test
    fun figuresAndNamesFromThePassagesAreSupported() {
        val answer = """
            **Answer:** You spent **Rs 1,090.00** in November 2026 [1].
            **Details**
            - **Rs 706** at **GROCERYSHOP** on 06 Nov [1]
            - Designation: **AI Engineer**, CTC **Rs 1200000** a year, joined on 15/01/2025 [2]
        """.trimIndent()
        val result = AnswerCheck.check(answer, evidence)
        assertTrue(result.unsupported.toString(), result.supported)
        assertTrue(result.checked >= 6)
    }

    @Test
    fun inventedFiguresDatesAndNamesAreReported() {
        val answer = """
            **Answer:** You spent **Rs 4,500.00** in November [1].
            - **Rs 2,300** at **Amazon** on 12-11-2026 [1]
            - Reporting manager: **Suresh Kumar** [2]
        """.trimIndent()
        val result = AnswerCheck.check(answer, evidence)
        assertEquals(listOf("12-11-2026", "4,500.00", "2,300", "Amazon", "Suresh Kumar"), result.unsupported)
    }

    @Test
    fun citationsListNumbersAndLayoutLabelsAreNotClaims() {
        val answer = "**Answer:** I could not find this in your documents.\n\n1. Add the document [3]\n2. Try again [1, 2]"
        val result = AnswerCheck.check(answer, evidence)
        assertEquals(0, result.checked)
    }

    @Test
    fun aSumTheModelWorkedOutIsNotPresentedAsRead() {
        // 706 + 90 = 796 is nowhere in the data: the app should mark it, not show it as a fact from the user's SMS.
        val result = AnswerCheck.check("Those two payments add up to **Rs 796**.", evidence)
        assertEquals(listOf("796"), result.unsupported)
    }

    @Test
    fun theSdkChecksAReplyAgainstWhatThatRequestWasGiven() = runBlocking {
        val file = File.createTempFile("tiny", ".fake").apply { deleteOnExit() }
        val backend = FakeBackend(tokens = listOf("The code is ", "**4471**", ", set by ", "**Meera**", "."))
        Tune2AI.Builder.forTests(FakePlatform()).addBackend(backend)
            .addPromptTemplate(PromptTemplate("assistant", 1, "Be concise.")).defaultPromptTemplate("assistant")
            .contextInLatestMessage(true).build().use { ai ->
                ai.models.register(fakeModel(path = file.path))
                // With redaction on, the guard hides "4471" as a code and the check rightly reports it; Studio runs without it.
                ai.privacy.redactSensitive = false
                ai.knowledge.add("h", "Handbook.md", "The server room door code is 4471 and it changes monthly.")
                val events = ai.chat.send("what is the server room door code").toList()
                val requestId = events.first().requestId.value
                val reply = events.filterIsInstance<com.tune2ai.sdk.api.Tune2AIEvent.TextDelta>().joinToString("") { it.text }
                val result = ai.checkAnswer(requestId, reply)!!
                assertEquals(listOf("Meera"), result.unsupported) // the code is in the handbook; the name is not
                assertEquals(null, ai.checkAnswer("unknown-request", reply))
            }
    }
}
