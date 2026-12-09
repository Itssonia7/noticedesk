package com.noticedesk.api.agent;

import com.noticedesk.api.testsupport.CapturingLlmFactory;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** The upload-time parse never sends the uploaded file's name: the model sees a neutral "notice.<ext>". */
class ParseNeutralFilenameTest {

    @Test
    void theFileNameSentIsAlwaysNeutral() {
        assertEquals("notice.pdf", DocumentParsingAgent.neutralFilename("Kapoor Textiles reply draft FINAL.PDF"));
        assertEquals("notice.png", DocumentParsingAgent.neutralFilename("scan.png"));
        assertEquals("notice", DocumentParsingAgent.neutralFilename("no extension"));
        assertEquals("notice", DocumentParsingAgent.neutralFilename(null));
        assertEquals("notice", DocumentParsingAgent.neutralFilename("weird.ext with space"));
    }

    @Test
    void theParsePromptCarriesTheNeutralNameOnly() {
        CapturingLlmFactory models = new CapturingLlmFactory(CapturingLlmFactory.props(), DocumentParsingPrivacyTest::echo);
        DocumentParsingAgent.ParseInput in = new DocumentParsingAgent.ParseInput("00000000-0000-4000-8000-000000000e01",
                "Kapoor Textiles Ludhiana notice.pdf", "web_upload", DocumentParsingPrivacyTest.notice(), "local", 1);
        DocumentParsingPrivacyTest.agent(models).parseDocument(in);
        String sent = models.sent.get(0);
        assertFalse(sent.contains("Kapoor") || sent.contains("Ludhiana"), "the uploaded file name never reaches the model");
        assertTrue(sent.contains("notice.pdf"), "a neutral name is sent instead");
    }
}
