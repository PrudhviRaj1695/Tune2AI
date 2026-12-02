package com.tune2ai.studio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class KnowledgeConnectorTest {
    @Test
    public void supportedTypesIncludeDocumentsButNotMedia() {
        assertTrue(KnowledgeConnector.supported("Report.PDF", null));
        assertTrue(KnowledgeConnector.supported("notes.md", null));
        assertTrue(KnowledgeConnector.supported("letter.docx", null));
        assertTrue(KnowledgeConnector.supported("budget.xlsx", null));
        assertTrue(KnowledgeConnector.supported("deck.pptx", null));
        assertTrue(KnowledgeConnector.supported("data.csv", null));
        assertTrue(KnowledgeConnector.supported("page.html", null));
        assertFalse(KnowledgeConnector.supported("old.doc", "application/msword"));
        assertTrue(KnowledgeConnector.supported("README", "text/plain"));
        assertFalse(KnowledgeConnector.supported("holiday.jpg", "image/jpeg"));
        assertFalse(KnowledgeConnector.supported("song.mp3", null));
    }

    @Test
    public void extensionIsLowercasedAndOptional() {
        assertEquals("md", KnowledgeConnector.extension("Notes.MD"));
        assertEquals("docx", KnowledgeConnector.extension("a.b.docx"));
        assertEquals("", KnowledgeConnector.extension("README"));
    }
}
