package com.noticedesk.api.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.exception.AppException;
import com.noticedesk.api.testsupport.CapturingLlmFactory;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * The legacy one-shot draft ({@code POST /v1/notices/{id}/draft} with {@code drafting.legacy-one-shot=true}) sends
 * the matter context and the partner's instructions anonymised and stores the draft with the real values. Synthetic
 * client, allow-listed placeholder GSTIN, fictional officer and address; the model client is a recording fake.
 */
class LegacyOneShotDraftPrivacyTest {

    static final String LEGAL_NAME = "Zeta Alloys Private Limited";
    static final String TRADE_NAME = "Zeta Metal Works";
    static final String PAN = "ZZZZZ9999Z";
    static final String GSTIN = "27ZZZZZ9999Z1Z9";
    static final String ADDRESS_LINE = "Plot No. 12, MIDC Industrial Area";
    static final String OFFICER = "Suresh Narayan Iyer";

    static final List<String> SEEDED = List.of("zeta", LEGAL_NAME, TRADE_NAME, PAN, GSTIN, ADDRESS_LINE, "midc industrial",
            OFFICER, "suresh", "narayan iyer");

    static String excerpt() {
        return String.join("\n", List.of(
                "FORM GST DRC-01",
                "To,",
                "M/s ZETA ALLOYS PRIVATE LIMITED",
                ADDRESS_LINE + ", Andheri (East),",
                "Mumbai, Maharashtra - 400093",
                "GSTIN: " + GSTIN,
                "1. M/s Zeta Alloys Private Limited (trading as " + TRADE_NAME + ") availed ITC of Rs. 10,000 on hire",
                "charges, proposed to be denied under Section 17(5).",
                "(" + OFFICER + ")",
                "Assistant Commissioner of State Tax"));
    }

    private static String field(String prompt, String key) {
        Matcher m = Pattern.compile(key + "=([^,}]+)").matcher(prompt);
        return m.find() ? m.group(1).strip() : "?";
    }

    /** The draft names the client by the (masked) values the model was sent. */
    static String echo(String prompt) {
        String name = field(prompt, "client_legal_name");
        String gstin = field(prompt, "identifier_value");
        return "{\"sections\": [{\"num\": 1, \"title\": \"Reply of " + name + "\", \"body_html\": \"<p>" + name
                + " (GSTIN " + gstin + ") submits that Section 17(5) does not apply.</p>\"}], "
                + "\"internal_partner_note\": \"Check the hire agreements of " + name + ".\"}";
    }

    NamedParameterJdbcTemplate db;
    Map<String, Object> stored;

    WorkflowDispatcher dispatcher(CapturingLlmFactory models) {
        db = mock(NamedParameterJdbcTemplate.class);
        Map<String, Object> ctx = new HashMap<>();
        ctx.put("law", "GST");
        ctx.put("document_type", "DRC-01");
        ctx.put("client_legal_name", "ZETA ALLOYS PRIVATE LIMITED");
        ctx.put("client_pan", PAN);
        ctx.put("identifier_value", GSTIN);
        ctx.put("state_name", "Maharashtra");
        ctx.put("notice_ocr_excerpt", excerpt());
        when(db.queryForList(contains("FROM notices n"), anyMap())).thenReturn(List.of(ctx));
        Map<String, Object> client = new HashMap<>();
        client.put("legal_name", LEGAL_NAME);
        client.put("trade_name", TRADE_NAME);
        client.put("pan", PAN);
        client.put("identifier_value", GSTIN);
        when(db.queryForList(contains("FROM clients c"), anyMap())).thenReturn(List.of(client));
        when(db.queryForObject(contains("MAX(version)"), anyMap(), eq(Integer.class))).thenReturn(0);
        when(db.queryForObject(contains("INSERT INTO drafts"), anyMap(), eq(UUID.class))).thenAnswer(inv -> {
            stored = inv.getArgument(1);
            return UUID.randomUUID();
        });
        AppProperties p = CapturingLlmFactory.props();
        p.getDrafting().setLegacyOneShot(true);
        return new WorkflowDispatcher(models, db, new ObjectMapper(), p);
    }

    static Map<String, Object> job() {
        Map<String, Object> job = new HashMap<>();
        job.put("notice_id", UUID.randomUUID().toString());
        job.put("matter_id", UUID.randomUUID().toString());
        job.put("tenant_id", "00000000-0000-4000-8000-00000000000a");
        job.put("partner_instructions", "Stress that " + TRADE_NAME + " used the vehicles for business.");
        return job;
    }

    @Test
    void noSeededIdentifierReachesTheModelAndTheStoredDraftHasTheRealValues() {
        CapturingLlmFactory models = new CapturingLlmFactory(CapturingLlmFactory.props(), LegacyOneShotDraftPrivacyTest::echo);

        dispatcher(models).dispatchGenerateDraft(job());

        assertEquals(1, models.sent.size());
        assertEquals(List.of(), models.leaked(SEEDED), "seeded identifiers in the outgoing prompt");
        String sent = models.sent.get(0);
        assertTrue(sent.contains("REGIME GUIDANCE") && sent.contains("Section 17(5)") && sent.contains("used the vehicles"),
                "the prompt is otherwise unchanged");

        String sections = String.valueOf(stored.get("sections"));
        assertTrue(sections.contains("Reply of ZETA ALLOYS PRIVATE LIMITED"), sections);
        assertTrue(sections.contains("(GSTIN " + GSTIN + ")"), sections);
        assertEquals("Check the hire agreements of ZETA ALLOYS PRIVATE LIMITED.", stored.get("note"));
        assertFalse((sections + stored.get("note")).toUpperCase(Locale.ROOT).contains("NOTICEE"), sections);
    }

    @Test
    void aPlaceholderLeftAfterRestoreIsNotStored() {
        CapturingLlmFactory models = new CapturingLlmFactory(CapturingLlmFactory.props(),
                p -> "{\"sections\": [{\"num\": 1, \"title\": \"T\", \"body_html\": \"NOTICEE COMPANYS reply\"}]}");
        var e = assertThrows(AppException.class, () -> dispatcher(models).dispatchGenerateDraft(job()));
        assertEquals("draft_restore_failed", e.getCode());
        assertNull(stored, "nothing stored");
    }
}
