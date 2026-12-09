package com.noticedesk.api.service.ocr;

import com.noticedesk.api.config.AppProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.Optional;

@Slf4j
@Service
@RequiredArgsConstructor
public class OcrFactory {

    private final AppProperties properties;

    private volatile OcrProvider primaryProvider;

    public OcrProvider getPrimaryProvider() {
        if (primaryProvider == null) {
            synchronized (this) {
                if (primaryProvider == null) {
                    primaryProvider = buildProvider(properties.getOcr().getProviderPrimary());
                    log.info("ocr_primary_provider={}", primaryProvider.getName());
                }
            }
        }
        return primaryProvider;
    }

    public Optional<OcrProvider> getFallbackProvider() {
        String fallback = properties.getOcr().getProviderFallback();
        if (fallback == null || fallback.isBlank()) return Optional.empty();
        return Optional.of(buildProvider(fallback));
    }

    /**
     * The message that refuses an upload or a draft when OCR is the stub while a real model provider is configured
     * (the stub returns canned text, so the model would bill for drafting on text that is not the notice), or null.
     */
    public String stubOcrRefusal() {
        String ocr = configuredName(properties.getOcr().getProviderPrimary());
        if (!"stub".equals(ocr) || !realLlmConfigured(properties)) return null;
        return "OCR is set to the stub (OCR_PROVIDER_PRIMARY=stub), which returns canned text, while a real AI provider is "
                + "configured: the notice would be parsed and drafted on text that is not the notice. Set "
                + "OCR_PROVIDER_PRIMARY=local (the PDF's own text, or tesseract for a scan) and restart.";
    }

    /** True when any model provider the website can use is not the stub. */
    public static boolean realLlmConfigured(AppProperties p) {
        AppProperties.Llm llm = p.getLlm();
        for (String agent : java.util.List.of("matching", "parsing", "new_issue", "high_stakes")) {
            String name = llm.providerForAgent(agent);
            if (name != null && !name.isBlank() && !"stub".equalsIgnoreCase(name.trim())) return true;
        }
        return false;
    }

    static String configuredName(String name) {
        return name != null && !name.isBlank() ? name.trim().toLowerCase(java.util.Locale.ROOT) : LocalOcrProvider.NAME;
    }

    private OcrProvider buildProvider(String name) {
        String n = configuredName(name);
        return switch (n) {
            case "stub" -> new StubOcrProvider();
            // no network: PDFBox text layer, else the system tesseract command (see LocalOcrProvider)
            case LocalOcrProvider.NAME -> new LocalOcrProvider();
            case "gemini" -> {
                AppProperties.Ocr.Gemini g = properties.getOcr().getGemini();
                String model = g.getModel() != null && !g.getModel().isBlank() ? g.getModel() : properties.getLlm().getGemini().getModel();
                yield new GeminiOcrProvider(properties.getLlm().getGemini().getApiKey(), model, g.getMaxOutputTokens(), g.getTimeoutSeconds());
            }
            // google_doc_ai / azure_doc_intel have settings but no client yet: refused, never a silent stub
            case "google_doc_ai", "azure_doc_intel" -> throw new OcrException("OCR provider '" + n + "' is not implemented in "
                    + "this build; set OCR_PROVIDER_PRIMARY=local (or gemini) and restart. No OCR was run.");
            default -> throw new OcrException("Unknown OCR provider '" + n + "' (valid: local, gemini, stub); set "
                    + "OCR_PROVIDER_PRIMARY=local and restart. No OCR was run.");
        };
    }
}
