package com.noticedesk.api.service.ocr;

import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.controller.DocumentController;
import com.noticedesk.api.exception.AppValidationException;
import com.noticedesk.api.security.AuthClaims;
import com.noticedesk.api.security.TenantContextHolder;
import com.noticedesk.api.service.AuditService;
import com.noticedesk.api.service.llm.ApiUsageLogService;
import com.noticedesk.api.service.storage.StorageFactory;
import com.noticedesk.api.workflow.DraftPreflightChecks;
import com.noticedesk.api.workflow.ParseAndRouteWorkflow;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * OCR defaults to local; unimplemented providers fail loudly instead of falling back to the stub; the stub is
 * refused for uploads and drafts whenever a real AI provider is configured.
 */
class OcrDefaultsAndStubRefusalTest {

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    private static AppProperties withOcr(String ocr, String llm) {
        AppProperties p = new AppProperties();
        if (ocr != null) p.getOcr().setProviderPrimary(ocr);
        p.getLlm().setProviderPrimary(llm);
        return p;
    }

    @Test
    void theDefaultIsLocal() {
        assertEquals("local", new AppProperties().getOcr().getProviderPrimary());
        assertEquals(LocalOcrProvider.NAME, new OcrFactory(new AppProperties()).getPrimaryProvider().getName());
        assertEquals(LocalOcrProvider.NAME, new OcrFactory(withOcr("", "stub")).getPrimaryProvider().getName());
    }

    @Test
    void unimplementedOrUnknownProvidersFailLoudlyAndNeverBecomeTheStub() {
        for (String name : new String[]{"google_doc_ai", "azure_doc_intel", "something_else"}) {
            OcrException e = assertThrows(OcrException.class, () -> new OcrFactory(withOcr(name, "stub")).getPrimaryProvider(), name);
            assertTrue(e.getMessage().contains("OCR_PROVIDER_PRIMARY=local"), e.getMessage());
        }
    }

    @Test
    void theStubIsRefusedOnlyWithARealAiProvider() {
        assertNotNull(new OcrFactory(withOcr("stub", "anthropic")).stubOcrRefusal());
        assertNull(new OcrFactory(withOcr("stub", "stub")).stubOcrRefusal(), "stub with stub: the free rehearsal");
        assertNull(new OcrFactory(withOcr("local", "anthropic")).stubOcrRefusal());
        AppProperties parsingOnGemini = withOcr("stub", "stub");
        parsingOnGemini.getLlm().setProviderParsing("gemini");
        assertNotNull(new OcrFactory(parsingOnGemini).stubOcrRefusal(), "any real provider counts");
    }

    @Test
    void anUploadIsRefusedBeforeAnythingIsStoredWhenOcrIsTheStubAndAiIsReal() {
        AppProperties p = withOcr("stub", "anthropic");
        StorageFactory storage = mock(StorageFactory.class);
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        DocumentController c = new DocumentController(jdbc, p, storage, new OcrFactory(p), mock(ParseAndRouteWorkflow.class),
                mock(AuditService.class), null);
        TenantContextHolder.set(new AuthClaims(UUID.randomUUID().toString(), UUID.randomUUID().toString(), null));
        AppValidationException e = assertThrows(AppValidationException.class, () -> c.uploadDocument(
                new MockMultipartFile("file", "notice.pdf", "application/pdf", new byte[]{1, 2, 3}), "web_upload"));
        assertTrue(e.getMessage().contains("OCR_PROVIDER_PRIMARY=local"), e.getMessage());
        verifyNoInteractions(storage, jdbc);
    }

    @Test
    void aDraftIsRefusedAtZeroCostWhenOcrIsTheStubAndAiIsReal() {
        AppProperties p = withOcr("stub", "anthropic");
        DraftPreflightChecks checks = new DraftPreflightChecks(mock(com.noticedesk.api.workflow.V7DraftRunner.class), p,
                new ApiUsageLogService(null, p), new OcrFactory(p), null, null);
        String problem = invoke(checks, Map.of("notice_id", UUID.randomUUID().toString(), "tenant_id", UUID.randomUUID().toString()));
        assertNotNull(problem);
        assertTrue(problem.contains("No model call was made (cost INR 0)"), problem);
        assertNull(invoke(new DraftPreflightChecks(mock(com.noticedesk.api.workflow.V7DraftRunner.class), withOcr("local", "anthropic"),
                new ApiUsageLogService(null, p), new OcrFactory(withOcr("local", "anthropic")), null, null), Map.of()));
    }

    private static String invoke(DraftPreflightChecks checks, Map<String, Object> job) {
        try {
            var m = DraftPreflightChecks.class.getDeclaredMethod("stubOcrProblem", Map.class);
            m.setAccessible(true);
            return (String) m.invoke(checks, job);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
