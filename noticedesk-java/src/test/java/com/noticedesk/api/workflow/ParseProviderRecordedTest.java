package com.noticedesk.api.workflow;

import com.noticedesk.api.agent.DocumentParsingAgent;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The notice page said "the document parser ran with the stub provider" for every notice without a free-text summary,
 * even when a real provider had parsed it. The stored parse now records its provider, and the page says "stub" only
 * when this field says so.
 */
class ParseProviderRecordedTest {

    @Test
    void theStoredParseNamesTheProviderThatProducedIt() {
        DocumentParsingAgent.ParsedDocument real = new DocumentParsingAgent.ParsedDocument(Map.of("document_type", "DRC-01"),
                "v1", "some-model", "anthropic", 10, 5);
        Map<String, Object> payload = InboxParseService.withProvider(real).payload();
        assertEquals("anthropic", payload.get(InboxParseService.PARSE_PROVIDER_KEY));
        assertEquals("DRC-01", payload.get("document_type"));

        DocumentParsingAgent.ParsedDocument stub = new DocumentParsingAgent.ParsedDocument(Map.of(), "v1", "stub", "stub", 0, 0);
        assertEquals("stub", InboxParseService.withProvider(stub).payload().get(InboxParseService.PARSE_PROVIDER_KEY));
    }
}
