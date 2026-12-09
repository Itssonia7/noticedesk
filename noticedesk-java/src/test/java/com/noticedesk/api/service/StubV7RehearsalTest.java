package com.noticedesk.api.service;

import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.service.llm.LlmFactory;
import com.noticedesk.api.service.llm.StubLlmProvider;
import com.noticedesk.api.testsupport.TestAppProperties;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * With the stub provider (no keys, no model models set) the v7 draft run gets through matching and the writers on
 * canned answers and produces a complete draft, so the whole website flow can be rehearsed at no cost; the partner
 * note says plainly that it is stub output. Synthetic notice.
 */
class StubV7RehearsalTest {

    private static AppProperties stubProps() {
        AppProperties p = TestAppProperties.fromApplicationYml();
        p.getLlm().setProviderPrimary("stub");
        p.getLlm().setModelMatching("");
        p.getLlm().setModelPartialDrafting("");
        p.getLlm().setModelNewIssue("");
        p.getLlm().setModelHighStakes("");
        return p;
    }

    @Test
    void theStubRunProducesACompleteDraftLabelledAsStubOutput() {
        AppProperties props = stubProps();
        V7DraftPipelineService service = V7DraftRunPrivacyTest.service(props, new LlmFactory(props));
        V7DraftPipelineService.DraftOutcome out = service.run(V7DraftRunPrivacyTest.request(V7DraftRunPrivacyTest.syntheticNotice()));

        assertFalse(out.restored().draft().sections().isEmpty(), "a draft");
        String note = out.restored().draft().internalPartnerNote();
        assertNotNull(note);
        assertTrue(note.contains("STUB OUTPUT"), "labelled as stub output: " + note);
        assertEquals(0, out.spentInr().signum(), "nothing billed");
    }

    @Test
    void theStubAnswersMatchingWithACannedResult() {
        String answer = new StubLlmProvider().generateText("... \"para_map\" ...", "NOTICE", 100, 0).content();
        assertTrue(answer.contains("\"issues\"") && answer.contains("\"para_map\""), answer);
    }

    @Test
    void theStubParseReadsTheIdentifiersOffTheText() {
        String answer = new StubLlmProvider().generateText("Return document_type and the parse fields",
                "FORM GST ASMT-10 ... GSTIN: 27AAACZ1111Q1Z5 ... Financial Year 2021-22", 100, 0).content();
        assertTrue(answer.contains("27AAACZ1111Q1Z5"), answer);
        assertTrue(answer.contains("\"ASMT-10\""), answer);
        assertTrue(answer.contains("\"2021-22\""), answer);
        assertNotNull(Map.of());
    }
}
