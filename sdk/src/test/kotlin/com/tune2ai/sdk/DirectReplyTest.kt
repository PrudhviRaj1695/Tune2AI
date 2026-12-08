package com.tune2ai.sdk

import com.tune2ai.sdk.api.Tune2AIEvent
import com.tune2ai.sdk.services.prompt.PromptTemplate
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** When the app already knows the whole answer, it says it itself: a small model asked to "write one line" writes more. */
class DirectReplyTest {
    private val file = File.createTempFile("tiny", ".fake").apply { deleteOnExit() }

    private fun run(question: String, setup: suspend (Tune2AI) -> Unit = {}): Pair<String, FakeBackend> {
        val backend = FakeBackend(tokens = listOf("An invented email from John Smith."))
        var text = ""
        Tune2AI.Builder.forTests(FakePlatform()).addBackend(backend)
            .addPromptTemplate(PromptTemplate("assistant", 1, "Be concise.")).defaultPromptTemplate("assistant")
            .contextInLatestMessage(true).build().use { ai ->
                runBlocking {
                    ai.models.register(fakeModel(path = file.path))
                    ai.knowledge.documentsOnly = true
                    setup(ai)
                    val events = ai.chat.send(question).toList()
                    assertTrue(events.last() is Tune2AIEvent.Completed)
                    text = events.filterIsInstance<Tune2AIEvent.TextDelta>().joinToString("") { it.text }
                }
            }
        return text to backend
    }

    @Test
    fun nothingMatchingIsAnsweredWithoutRunningTheModel() {
        val (text, backend) = run("what is the zebra invoice number for quartz") {
            it.knowledge.add("h", "Handbook.md", "The server room door code is 4471 and it changes monthly.")
        }
        assertTrue(text, text.startsWith("**Answer:** I could not find this in your documents."))
        assertFalse(text.contains("John Smith"))
        assertEquals(null, backend.lastRequest)
    }

    @Test
    fun aVagueQuestionAboutMyDocsListsWhatIsIndexed() {
        val (text, backend) = run("What do youbabout my docs") {
            it.knowledge.add("h", "Handbook.md", "The server room door code is 4471 and it changes monthly.")
            it.knowledge.add("conn:sms:a", "SMS HDFC 2026-11", "Debited Rs 100 at Shop")
        }
        assertTrue(text, text.contains("Handbook.md"))
        assertTrue(text, text.contains("From your phone"))
        assertEquals(null, backend.lastRequest)
    }

    @Test
    fun aSpecificQuestionStillGoesToTheModel() {
        val (text, backend) = run("what is the server room door code") {
            it.knowledge.add("h", "Handbook.md", "The server room door code is 4471 and it changes monthly.")
        }
        assertTrue(text, text.contains("John Smith")) // the fake model's output: it was run
        assertTrue(backend.lastRequest != null)
    }
}
