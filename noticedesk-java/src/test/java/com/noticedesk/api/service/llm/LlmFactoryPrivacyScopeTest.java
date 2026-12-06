package com.noticedesk.api.service.llm;

import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.service.privacy.AnonymisationMap;
import com.noticedesk.api.service.privacy.KnownIdentifiers;
import com.noticedesk.api.service.privacy.PromptPrivacyGuard;
import com.noticedesk.api.testsupport.CapturingLlmFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The outgoing-prompt guard is enforced where providers are handed out ({@link LlmFactory}), not per call site: inside
 * a privacy scope every provider checks every prompt; on a website request with no scope open every call is refused.
 * Synthetic identifiers only; the provider client is a recording fake.
 */
class LlmFactoryPrivacyScopeTest {

    static final String PAN = "ZZZZZ9999Z";
    static final String GSTIN = "27ZZZZZ9999Z1Z9";
    static final String NAME = "Zeta Alloys Private Limited";

    static PromptPrivacyGuard guard() {
        return PromptPrivacyGuard.of(new AnonymisationMap(), new KnownIdentifiers()
                .add(AnonymisationMap.KIND_TAXPAYER_NAME, NAME)
                .add(AnonymisationMap.KIND_PAN, PAN)
                .add(AnonymisationMap.KIND_GSTIN, GSTIN));
    }

    @AfterEach
    void clearRequest() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void insideAScopeAPromptWithARealIdentifierIsRefusedBeforeTheProvider() {
        CapturingLlmFactory models = new CapturingLlmFactory(CapturingLlmFactory.props(), u -> "{}");
        try (DraftRunContext ignored = DraftRunContext.openPrivacyScope(UUID.randomUUID(), guard())) {
            LlmProvider triage = models.getGeminiProviderForAgent("triage");
            var e = assertThrows(PrivacyGuardedLlmProvider.PromptPrivacyException.class,
                    () -> triage.generateText("system", "client is ZETA ALLOYS PVT LTD", 100, 0.0));
            assertTrue(e.getMessage().contains("taxpayer_name"), e.getMessage());
            assertFalse(e.getMessage().toLowerCase().contains("zeta"), "the refusal never repeats the value");
            assertThrows(PrivacyGuardedLlmProvider.PromptPrivacyException.class,
                    () -> models.getLlmForAgent("parsing").generateText("PAN " + PAN, "u", 100, 0.0));
            assertThrows(PrivacyGuardedLlmProvider.PromptPrivacyException.class,
                    () -> models.getLlmForAgent("drafting").withTemperature(0.2).generateText("s", "GSTIN " + GSTIN));
            assertTrue(models.sent.isEmpty(), "nothing reached the provider: " + models.sent.size());

            triage.generateText("system", "client is NOTICEE COMPANY", 100, 0.0);
            assertEquals(1, models.sent.size());
        }
    }

    @Test
    void onAWebsiteRequestWithNoScopeEveryCallIsRefused() {
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest()));
        CapturingLlmFactory models = new CapturingLlmFactory(CapturingLlmFactory.props(), u -> "{}");
        LlmProvider p = models.getLlmForAgent("drafting");
        var e = assertThrows(PrivacyGuardedLlmProvider.PromptPrivacyException.class,
                () -> p.generateText("system", "nothing identifying", 100, 0.0));
        assertTrue(e.getMessage().contains("no anonymisation scope"), e.getMessage());
        assertThrows(PrivacyGuardedLlmProvider.PromptPrivacyException.class,
                () -> models.getGeminiProviderForAgent("triage").generateText("s", "u", 10, 0.0));
        assertTrue(models.sent.isEmpty());

        // the same request with a scope open: the call is checked and made
        try (DraftRunContext ignored = DraftRunContext.openPrivacyScope(null, guard())) {
            models.getLlmForAgent("drafting").generateText("system", "nothing identifying", 100, 0.0);
        }
        assertEquals(1, models.sent.size());
    }

    @Test
    void theStubAndCallsOffAWebsiteRequestAreUnchanged() {
        CapturingLlmFactory models = new CapturingLlmFactory(CapturingLlmFactory.props(), u -> "{}");
        models.getLlmForAgent("drafting").generateText("s", "u", 10, 0.0);   // scheduled job / offline runner
        assertEquals(1, models.sent.size());

        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest()));
        AppProperties stub = new AppProperties();
        stub.getLlm().setProviderPrimary("stub");
        LlmProvider p = new LlmFactory(stub).getLlmForAgent("drafting");
        assertFalse(p instanceof PrivacyGuardedLlmProvider, "the stub sends nothing anywhere");
    }
}
