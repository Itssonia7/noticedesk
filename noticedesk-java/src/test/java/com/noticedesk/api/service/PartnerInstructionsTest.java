package com.noticedesk.api.service;

import com.noticedesk.api.config.AppProperties;
import org.junit.jupiter.api.Test;

import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The partner's instructions from the draft dialog reach the v7 writers, anonymised in the same pass as the notice
 * and stated plainly as instructions from the reviewing partner; the matching prompt does not change. Synthetic
 * notice, fake model client.
 */
class PartnerInstructionsTest {

    static final String INSTRUCTIONS = "Stress that Zeta Alloys Private Limited reconciled every invoice for GSTIN "
            + V7DraftRunPrivacyTest.TAXPAYER_GSTIN + "; keep the tone measured.";

    private static V7DraftPipelineService.DraftRequest request(String instructions) {
        V7DraftPipelineService.DraftRequest r = V7DraftRunPrivacyTest.request(V7DraftRunPrivacyTest.syntheticNotice());
        return new V7DraftPipelineService.DraftRequest(r.tenantId(), r.noticeId(), UUID.randomUUID(), r.noticeText(), r.known(),
                r.documentType(), r.noticeSection(), r.issueDate(), r.financialYear(), r.tone(), instructions);
    }

    private static V7DraftRunPrivacyTest.FakeModels models(AppProperties props) {
        return new V7DraftRunPrivacyTest.FakeModels(props, Map.of("matching", V7DraftRunPrivacyTest.MATCHING_JSON,
                "new_issue", V7DraftRunPrivacyTest.NEW_ISSUE_JSON, "partial_drafting", "{\"variables\": {}}",
                "shortlist", "{\"card_ids\": [\"CARD-900\"]}"));
    }

    @Test
    void theWritersReceiveTheAnonymisedInstructionsLabelledAsThePartnersAndMatchingDoesNot() {
        AppProperties props = V7DraftRunPrivacyTest.props();
        V7DraftRunPrivacyTest.FakeModels models = models(props);
        V7DraftRunPrivacyTest.service(props, models).run(request(INSTRUCTIONS));

        boolean writerSawThem = false;
        for (int i = 0; i < models.prompts.size(); i++) {
            String agent = models.agents.get(i);
            String prompt = models.prompts.get(i);
            String lower = prompt.toLowerCase(Locale.ROOT);
            // never a real identifier, whatever the agent (the run's privacy guard would refuse it anyway)
            assertFalse(prompt.contains(V7DraftRunPrivacyTest.TAXPAYER_GSTIN), agent + " saw the real GSTIN");
            assertFalse(lower.contains("zeta alloys"), agent + " saw the real name");
            if ("new_issue".equals(agent)) {
                assertTrue(prompt.contains("INSTRUCTIONS FROM THE REVIEWING PARTNER"), "labelled as the partner's instructions");
                assertTrue(prompt.contains("reconciled every invoice") && prompt.contains("keep the tone measured"), prompt);
                writerSawThem = true;
            }
            if ("matching".equals(agent) || "shortlist".equals(agent)) {
                assertFalse(prompt.contains("REVIEWING PARTNER"), "the matching prompt is unchanged");
                assertFalse(prompt.contains("reconciled every invoice"), "matching does not see the instructions");
            }
        }
        assertTrue(writerSawThem, "the new-issue writer was called with the instructions: " + models.agents);
    }

    @Test
    void withoutInstructionsTheWriterPromptHasNoPartnerBlock() {
        AppProperties props = V7DraftRunPrivacyTest.props();
        V7DraftRunPrivacyTest.FakeModels models = models(props);
        V7DraftRunPrivacyTest.service(props, models).run(request(null));
        for (String p : models.prompts) assertFalse(p.contains("REVIEWING PARTNER"));
    }

    @Test
    void theInstructionsAndTheNoticeShareOneMapping() {
        V7DraftPipelineService.PreparedRun run = V7DraftPipelineService.prepareWithInstructions(
                V7DraftRunPrivacyTest.syntheticNotice(), INSTRUCTIONS, V7DraftRunPrivacyTest.request("x").known());
        assertNotNull(run.instructions());
        assertFalse(run.instructions().contains(V7DraftRunPrivacyTest.TAXPAYER_GSTIN));
        assertFalse(run.notice().text().contains("[instructions from the reviewing partner follow]"), "the notice text is unchanged");
        // the placeholder of the GSTIN in the instructions is the one the notice uses
        String restored = run.notice().restore(run.instructions());
        assertTrue(restored.contains(V7DraftRunPrivacyTest.TAXPAYER_GSTIN), restored);
        assertNull(run.notice().privacy().violation(run.instructions()), "the guard passes the anonymised instructions");
        assertNotNull(run.notice().privacy().violation(INSTRUCTIONS), "the guard refuses the raw instructions");
    }
}
