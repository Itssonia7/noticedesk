package com.noticedesk.api.service.ocr;

import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.testsupport.TestAppProperties;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * OCR of the original PDF / image by a model provider ({@code OCR_PROVIDER_PRIMARY=gemini}) sends the document as it
 * is: it cannot be anonymised before the call. The switch that keeps OCR on the server is
 * {@code OCR_PROVIDER_PRIMARY=local} ({@code noticedesk.ocr.provider-primary}): the website's OCR routes (upload,
 * OCR retry, matter documents, e-mail intake) all use the primary provider, and the fallback provider is never called.
 */
class OcrLocalOnlySwitchTest {

    @Test
    void localSelectsTheOnServerProviderWhateverTheGeminiSettings() {
        AppProperties p = new AppProperties();
        p.getOcr().setProviderPrimary("local");
        p.getLlm().getGemini().setApiKey("test-key-not-real");
        p.getOcr().getGemini().setModel("test-ocr-model");
        OcrFactory f = new OcrFactory(p);
        assertInstanceOf(LocalOcrProvider.class, f.getPrimaryProvider());
        assertTrue(f.getFallbackProvider().isEmpty(), "no fallback configured");

        p.getOcr().setProviderPrimary(" LOCAL ");
        assertInstanceOf(LocalOcrProvider.class, new OcrFactory(p).getPrimaryProvider());
    }

    @Test
    void theDefaultIsLocal() throws Exception {
        // application.yml: OCR_PROVIDER_PRIMARY defaults to local (it used to be the stub, which drafted on canned text)
        AppProperties yml = TestAppProperties.fromApplicationYml();
        assertEquals("local", yml.getOcr().getProviderPrimary());
        assertInstanceOf(LocalOcrProvider.class, new OcrFactory(yml).getPrimaryProvider());
    }
}
