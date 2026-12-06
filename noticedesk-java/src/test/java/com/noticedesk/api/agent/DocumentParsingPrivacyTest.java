package com.noticedesk.api.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.service.IdentityService;
import com.noticedesk.api.service.llm.LlmException;
import com.noticedesk.api.testsupport.CapturingLlmFactory;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Document parsing (website upload {@code POST /v1/documents/upload}, the retry route and e-mail intake through the
 * inbox worker) sends the OCR text and file name anonymised and stores the parsed fields with the real values, so
 * routing still finds the client. Synthetic notice (fictional client, allow-listed placeholder GSTIN, fictional
 * officer and address); the model client is a recording fake that echoes what it was sent.
 */
class DocumentParsingPrivacyTest {

    static final String GSTIN = "27ZZZZZ9999Z1Z9";
    static final String PAN = "ZZZZZ9999Z";
    static final String OFFICER = "Suresh Narayan Iyer";
    static final String ADDRESS_LINE = "Plot No. 12, MIDC Industrial Area";

    static final List<String> SEEDED = List.of("zeta", GSTIN, PAN, OFFICER, "suresh", "narayan iyer", ADDRESS_LINE,
            "midc industrial");

    static String notice() {
        return String.join("\n", List.of(
                "FORM GST DRC-01",
                "Reference No.: ZD270326001234X   Dated: 24.05.2024",
                "To,",
                "M/s ZETA ALLOYS PRIVATE LIMITED",
                ADDRESS_LINE + ", Andheri (East),",
                "Mumbai, Maharashtra - 400093",
                "GSTIN: " + GSTIN,
                "PAN: " + PAN,
                "Sub: Show cause notice under Section 73 of the CGST Act, 2017 for FY 2019-20",
                "1. M/s Zeta Alloys Private Limited has availed ITC of Rs. 10,000 on hire charges which is proposed",
                "to be denied under Section 17(5).",
                "(" + OFFICER + ")",
                "Assistant Commissioner of State Tax",
                "Mumbai"));
    }

    private static String first(Pattern p, String s) {
        Matcher m = p.matcher(s);
        return m.find() ? m.group() : "?";
    }

    /** Echoes the values the model would read off the (masked) notice. */
    static String echo(String prompt) {
        String text = prompt.substring(prompt.indexOf("---- OCR TEXT BEGINS ----"));
        String gstin = first(Pattern.compile("\\b\\d{2}[A-Z]{5}\\d{4}[A-Z][1-9A-Z]Z[0-9A-Z]\\b"), text);
        String pan = first(Pattern.compile("(?<=PAN: )[A-Z]{5}\\d{4}[A-Z]"), text);
        String name = first(Pattern.compile("(?<=M/s )[A-Z][A-Z ]+[A-Z]"), text);
        String ref = first(Pattern.compile("(?<=Reference No\\.: )\\S+"), text);
        return "{\"document_type\": \"DRC-01\", \"law\": \"GST\", \"client_name_on_document\": \"" + name + "\", "
                + "\"pans_extracted\": [{\"value\": \"" + pan + "\", \"location\": \"header\"}], "
                + "\"gstins_extracted\": [{\"value\": \"" + gstin + "\", \"location\": \"header\"}], "
                + "\"notice_number\": \"" + ref + "\", \"din_or_rfn\": null, \"issue_date\": \"2024-05-24\", "
                + "\"financial_year\": \"2019-20\", \"authority\": \"Assistant Commissioner of State Tax\", "
                + "\"demand_amount\": 10000, \"issues\": [\"ITC of " + name + " on hire charges denied\"], "
                + "\"documents_required\": [], \"parse_confidence\": 0.9, \"fields_needing_review\": []}";
    }

    static DocumentParsingAgent agent(CapturingLlmFactory models) {
        return new DocumentParsingAgent(models, new IdentityService(Mockito.mock(NamedParameterJdbcTemplate.class)),
                CapturingLlmFactory.props(), new ObjectMapper());
    }

    static DocumentParsingAgent.ParseInput input() {
        return new DocumentParsingAgent.ParseInput("00000000-0000-4000-8000-000000000e01",
                "ZETA ALLOYS DRC-01 " + GSTIN + ".pdf", "email", notice(), "local", 1);
    }

    @Test
    void noSeededIdentifierReachesTheModelAndTheParsedFieldsAreReal() {
        CapturingLlmFactory models = new CapturingLlmFactory(CapturingLlmFactory.props(), DocumentParsingPrivacyTest::echo);

        DocumentParsingAgent.ParsedDocument out = agent(models).parseDocument(input());

        assertEquals(1, models.sent.size());
        assertEquals(List.of(), models.leaked(SEEDED), "seeded identifiers in the outgoing prompt");
        String sent = models.sent.get(0);
        assertTrue(sent.contains("Section 17(5)") && sent.contains("10,000") && sent.contains("DRC-01"), "facts are sent");

        Map<String, Object> p = out.payload();
        assertEquals(List.of(Map.of("value", GSTIN, "location", "header", "state_code", "27")), p.get("gstins_extracted"));
        assertEquals(List.of(Map.of("value", PAN, "location", "header")), p.get("pans_extracted"));
        assertEquals("ZETA ALLOYS PRIVATE LIMITED", p.get("client_name_on_document"));
        assertEquals("ZD270326001234X", p.get("notice_number"));
        assertEquals(List.of("ITC of ZETA ALLOYS PRIVATE LIMITED on hire charges denied"), p.get("issues"));
        assertFalse(p.toString().toUpperCase(Locale.ROOT).contains("NOTICEE"), p.toString());
    }

    @Test
    void aPlaceholderLeftAfterRestoreFailsTheParse() {
        CapturingLlmFactory models = new CapturingLlmFactory(CapturingLlmFactory.props(),
                u -> "{\"document_type\": \"DRC-01\", \"client_name_on_document\": \"NOTICEE COMPANYS\", \"parse_confidence\": 0.5}");
        var e = assertThrows(LlmException.class, () -> agent(models).parseDocument(input()));
        assertTrue(e.getMessage().contains("not stored"), e.getMessage());
    }
}
