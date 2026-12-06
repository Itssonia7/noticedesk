package com.noticedesk.api.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.service.llm.PrivacyGuardedLlmProvider;
import com.noticedesk.api.service.privacy.AnonymisationMap;
import com.noticedesk.api.service.privacy.KnownIdentifiers;
import com.noticedesk.api.testsupport.CapturingLlmFactory;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Triage ({@code POST /v1/notices/{id}/triage}) sends only anonymised data and stores / returns the real values. The
 * notice row is synthetic (fictional client "Zeta Alloys", allow-listed placeholder GSTIN, fictional officer and
 * address); the model client is a recording fake that answers with the masked values it was sent, so the restore is
 * exercised on exactly what a model would echo. No network, no database, no paid call.
 */
class NoticeTriagePrivacyTest {

    static final String LEGAL_NAME = "Zeta Alloys Private Limited";
    static final String TRADE_NAME = "Zeta Metal Works";
    static final String PAN = "ZZZZZ9999Z";
    static final String GSTIN = "27ZZZZZ9999Z1Z9";
    static final String ADDRESS_LINE = "Plot No. 12, MIDC Industrial Area";
    static final String OFFICER = "Suresh Narayan Iyer";
    static final String EMAIL = "accounts@zeta-alloys.example";

    /** Every seeded identifier: none may reach a model. */
    static final List<String> SEEDED = List.of("zeta", LEGAL_NAME, TRADE_NAME, PAN, GSTIN, ADDRESS_LINE, "midc industrial",
            OFFICER, "suresh", "narayan iyer", EMAIL);

    /** The notice row as {@code TriageController} loads it (the notice / client / registration join). */
    static Map<String, Object> noticeRow() {
        Map<String, Object> row = new HashMap<>();
        row.put("notice_id", "00000000-0000-4000-8000-000000000d01");
        row.put("tenant_id", "00000000-0000-4000-8000-00000000000a");
        row.put("law", "GST");
        row.put("document_type", "DRC-01");
        row.put("din_or_rfn", "ZD270326001234X");
        row.put("financial_year", "2019-20");
        row.put("client_legal_name", "ZETA ALLOYS PRIVATE LIMITED");
        row.put("client_pan", PAN);
        row.put("identifier_value", GSTIN);
        row.put("registration_type", "GSTIN");
        row.put("raw_extracted_json", "{\"client_name_on_document\": \"M/s Zeta Alloys Pvt Ltd\", "
                + "\"trade_name\": \"" + TRADE_NAME + "\", "
                + "\"authority\": \"Shri " + OFFICER + ", Superintendent of Central Tax\", "
                + "\"email\": \"" + EMAIL + "\", "
                + "\"pans_extracted\": [{\"value\": \"" + PAN + "\"}], \"gstins_extracted\": [{\"value\": \"" + GSTIN + "\"}]}");
        row.put("issue", "ITC of Rs. 10,000 availed by M/s ZETA ALLOYS PRIVATE LIMITED (GSTIN " + GSTIN
                + ") on hire charges is proposed to be denied under Section 17(5). Principal Place of Business: "
                + ADDRESS_LINE + ", Andheri (East), Mumbai, Maharashtra - 400093.");
        return row;
    }

    static KnownIdentifiers firmRecord() {
        return new KnownIdentifiers()
                .add(AnonymisationMap.KIND_TAXPAYER_NAME, LEGAL_NAME)
                .add(AnonymisationMap.KIND_TAXPAYER_NAME, TRADE_NAME)
                .add(AnonymisationMap.KIND_PAN, PAN)
                .add(AnonymisationMap.KIND_GSTIN, GSTIN)
                .add(AnonymisationMap.KIND_EMAIL, EMAIL);
    }

    private static String field(String prompt, String key) {
        Matcher m = Pattern.compile(key + "=([^,}]+)").matcher(prompt);
        return m.find() ? m.group(1).strip() : "?";
    }

    /** A model answer that names the client by exactly the (masked) values it was sent. */
    static String echoAnswer(String prompt) {
        String name = field(prompt, "client_legal_name");
        String pan = field(prompt, "client_pan");
        String gstin = field(prompt, "identifier_value");
        return "{\"summary\": \"" + name + " (PAN " + pan + ", GSTIN " + gstin + ") is asked to justify ITC on hire charges.\", "
                + "\"risk_level\": \"high\", \"checklist\": [{\"label\": \"GSTR-2A of " + gstin + " for FY 2019-20\", "
                + "\"rationale\": \"to show that " + name + " received the services\", \"is_required\": true}]}";
    }

    static NoticeTriageAgent agent(CapturingLlmFactory models) {
        return new NoticeTriageAgent(models, new ObjectMapper());
    }

    @Test
    void noSeededIdentifierReachesTheModelAndTheResultHasTheRealValues() {
        CapturingLlmFactory models = new CapturingLlmFactory(CapturingLlmFactory.props(), NoticeTriagePrivacyTest::echoAnswer);

        Map<String, Object> out = agent(models).generateTriage(noticeRow(), firmRecord());

        assertEquals(1, models.sent.size(), "one triage call");
        assertEquals(List.of("gemini"), models.providers, "the provider choice is unchanged");
        assertEquals(List.of(), models.leaked(SEEDED), "seeded identifiers in the outgoing prompt");
        String sent = models.sent.get(0);
        assertTrue(sent.contains("NOTICEE COMPANY"), "the client is named by its placeholder");
        assertTrue(sent.contains("Section 17(5)") && sent.contains("2019-20") && sent.contains("10,000"),
                "facts that are not identifiers are sent as they are");

        String summary = (String) out.get("summary");
        assertTrue(summary.contains("ZETA ALLOYS PRIVATE LIMITED"), summary);
        assertTrue(summary.contains(PAN) && summary.contains(GSTIN), summary);
        assertFalse(summary.toUpperCase(Locale.ROOT).contains("NOTICEE"), summary);
        assertEquals("high", out.get("risk_level"));
        @SuppressWarnings("unchecked")
        Map<String, Object> item = ((List<Map<String, Object>>) out.get("checklist")).get(0);
        assertEquals("GSTR-2A of " + GSTIN + " for FY 2019-20", item.get("name"));
        assertEquals("to show that ZETA ALLOYS PRIVATE LIMITED received the services", item.get("description"));
        assertEquals(true, item.get("required"));
    }

    @Test
    void theRowsOwnClientFieldsAreMaskedEvenWithoutTheFirmRecord() {
        CapturingLlmFactory models = new CapturingLlmFactory(CapturingLlmFactory.props(), NoticeTriagePrivacyTest::echoAnswer);
        Map<String, Object> out = agent(models).generateTriage(noticeRow());
        assertEquals(List.of(), models.leaked(List.of("zeta alloys", PAN, GSTIN)));
        assertTrue(((String) out.get("summary")).contains(GSTIN));
    }

    /**
     * What the guard does if the masking ever misses a value: the triage provider, inside the same privacy scope the
     * agent opens, refuses the unmasked notice row and nothing reaches the model.
     */
    @Test
    void theGuardRefusesTheCallWhenAnIdentifierSlipsThrough() {
        CapturingLlmFactory models = new CapturingLlmFactory(CapturingLlmFactory.props(), NoticeTriagePrivacyTest::echoAnswer);
        var scopeGuard = com.noticedesk.api.service.V7DraftPipelineService.prepare("Notice context", firmRecord()).privacy();
        try (var ignored = com.noticedesk.api.service.llm.DraftRunContext.openPrivacyScope(null, scopeGuard)) {
            var e = assertThrows(PrivacyGuardedLlmProvider.PromptPrivacyException.class, () -> models
                    .getGeminiProviderForAgent("triage").generateText("system", "Notice context:\n" + noticeRow(), 4000, 0.2));
            assertTrue(e.getMessage().contains("no call was made"), e.getMessage());
        }
        assertTrue(models.sent.isEmpty());
    }

    @Test
    void aPlaceholderLeftAfterRestoreIsRefusedNotStored() {
        // the model glues a word onto the placeholder, so it is no longer a whole token and is not restored
        CapturingLlmFactory models = new CapturingLlmFactory(CapturingLlmFactory.props(),
                p -> "{\"summary\": \"NOTICEE COMPANYS reply\", \"risk_level\": \"low\", \"checklist\": []}");
        assertThrows(NoticeTriageAgent.TriageRestoreException.class,
                () -> agent(models).generateTriage(noticeRow(), firmRecord()));
    }
}
