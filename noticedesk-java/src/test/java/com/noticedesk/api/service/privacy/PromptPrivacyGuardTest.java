package com.noticedesk.api.service.privacy;

import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.service.llm.DraftRunContext;
import com.noticedesk.api.service.llm.LlmFactory;
import com.noticedesk.api.service.llm.LlmFatalException;
import com.noticedesk.api.service.llm.LlmProvider;
import com.noticedesk.api.service.llm.LlmResponse;
import com.noticedesk.api.service.llm.PrivacyGuardedLlmProvider;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The known-identifier pass and the outgoing-prompt guard (synthetic party "ZETA ALLOYS", allow-listed placeholder
 * GSTIN; no real data).
 */
class PromptPrivacyGuardTest {

    static final String GSTIN = "27ZZZZZ9999Z1Z9";
    static final String PAN = "ZZZZZ9999Z";

    @Test
    void knownValuesTheLayoutPassMissedAreReplacedAndRestored() {
        // a body sentence naming the client in a way the layout pass does not treat as a name
        String text = "The assessee zeta alloys pvt. ltd. has filed returns.\nPAN of the assessee is " + PAN + ".";
        KnownIdentifiers known = new KnownIdentifiers()
                .add(AnonymisationMap.KIND_TAXPAYER_NAME, "Zeta Alloys Private Limited")
                .add(AnonymisationMap.KIND_PAN, PAN)
                .add(AnonymisationMap.KIND_GSTIN, GSTIN)
                .add(AnonymisationMap.KIND_PAN, "AB");   // too short: ignored
        assertEquals(3, known.values().size());
        NoticeAnonymiser.Result r = known.anonymise(text);
        assertFalse(r.text().toLowerCase().contains("zeta"), r.text());
        assertFalse(r.text().contains(PAN), r.text());
        assertTrue(r.text().contains(NoticeAnonymiser.TAXPAYER_PLACEHOLDER), r.text());
        String restored = NoticeAnonymiser.deAnonymise(r.text(), r.map());
        assertTrue(restored.contains(PAN), restored);
        assertTrue(restored.contains("Zeta Alloys Private Limited") || restored.toLowerCase().contains("zeta alloys pvt"), restored);
    }

    @Test
    void guardFindsAnyKnownOrMappedIdentifierAndNamesOnlyItsKind() {
        KnownIdentifiers known = new KnownIdentifiers().add(AnonymisationMap.KIND_TAXPAYER_NAME, "Zeta Alloys Private Limited")
                .add(AnonymisationMap.KIND_GSTIN, GSTIN);
        NoticeAnonymiser.Result r = known.anonymise("GSTIN: " + GSTIN + "\nShri Rakesh Kumar Sharma, Director, appeared.");
        PromptPrivacyGuard guard = PromptPrivacyGuard.of(r.map(), known);
        assertTrue(guard.size() >= 2);
        assertNull(guard.violation(r.text(), "Section 73 of the CGST Act"));
        assertEquals(AnonymisationMap.KIND_GSTIN, guard.violation("the GSTIN is " + GSTIN));
        assertEquals(AnonymisationMap.KIND_TAXPAYER_NAME, guard.violation("M/s ZETA ALLOYS PVT LTD"));
        assertNull(guard.violation("Zeta Alloysium"), "whole tokens only");
    }

    @Test
    void theFactoryGuardsEveryProviderInsideARunAndRefusesALeakingPrompt() {
        AppProperties props = new AppProperties();
        props.getLlm().setProviderPrimary("stub");
        LlmFactory factory = new LlmFactory(props);
        PromptPrivacyGuard guard = PromptPrivacyGuard.of(null, new KnownIdentifiers().add(AnonymisationMap.KIND_GSTIN, GSTIN));

        assertFalse(factory.getLlmForAgent("drafting") instanceof PrivacyGuardedLlmProvider, "no run open: unchanged");
        try (DraftRunContext ignored = DraftRunContext.open(UUID.randomUUID(), UUID.randomUUID(), null, guard)) {
            LlmProvider p = factory.getLlmForAgent("drafting");
            assertInstanceOf(PrivacyGuardedLlmProvider.class, p);
            LlmFatalException e = assertThrows(LlmFatalException.class,
                    () -> p.generateWithEffort("system", "notice prefix GSTIN " + GSTIN, "issue", "m", 100, "low", true));
            assertTrue(e.getMessage().contains("(gstin)"), e.getMessage());
            assertFalse(e.getMessage().contains(GSTIN), "the value is never in the message");
        }

        // the call never reaches the model
        List<String> sent = new ArrayList<>();
        LlmProvider recording = new LlmProvider() {
            public String getName() { return "rec"; }
            public String getModel() { return "rec"; }
            public LlmResponse generateText(String s, String u, int m, double t) {
                sent.add(u);
                return new LlmResponse("{}", "rec", "rec", 1, 1, "end_turn", 0, 0, null);
            }
        };
        PrivacyGuardedLlmProvider guarded = new PrivacyGuardedLlmProvider(recording, guard);
        assertThrows(LlmFatalException.class, () -> guarded.generateText("s", GSTIN, 10, 0.0));
        guarded.generateText("s", "27AAAAA0001A1Z1", 10, 0.0);
        assertEquals(List.of("27AAAAA0001A1Z1"), sent);
    }
}
