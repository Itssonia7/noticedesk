package com.noticedesk.api.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The bodies the website sends (apps/web/lib/api.ts: AddClientBody, AddRegistrationBody, CreateNoticeBody,
 * TransitionLifecycleBody) are snake_case; the Java records read only camelCase, so on a real run a client was saved
 * with an empty legal name, a registration was refused ("registrationType is required"), a notice was refused
 * ("clientId is required") and a lifecycle change was refused. Both spellings are read now. Synthetic values only.
 */
class WebsiteRequestBodiesTest {

    /** As the application reads request bodies (Spring Boot ignores fields a record does not declare). */
    private final ObjectMapper om = Jackson2ObjectMapperBuilder.json().build();

    @Test
    void addClientBodyAsTheWebsiteSendsIt() throws Exception {
        var r = om.readValue("""
                {"pan":"ABCDE1234F","legal_name":"Example Synthetic Traders Pvt Ltd","trade_name":"Example Traders",
                 "entity_type":"company","industry":"trading","auto_route_inbox_id":null}
                """, RoutingController.CreateClientRequest.class);
        assertEquals("Example Synthetic Traders Pvt Ltd", r.legalName());
        assertEquals("Example Traders", r.tradeName());
        assertEquals("company", r.entityType());
        assertEquals("Example Synthetic Traders Pvt Ltd",
                om.readValue("{\"pan\":\"ABCDE1234F\",\"legalName\":\"Example Synthetic Traders Pvt Ltd\"}",
                        RoutingController.CreateClientRequest.class).legalName());
    }

    @Test
    void addRegistrationBodyAsTheWebsiteSendsIt() throws Exception {
        var r = om.readValue("""
                {"client_id":"00000000-0000-4000-8000-000000000c01","registration_type":"GST",
                 "identifier_value":"27ABCDE1234F1Z5","state_code":"27","state_name":"Maharashtra"}
                """, RoutingController.AddRegistrationRequest.class);
        assertEquals("GST", r.registrationType());
        assertEquals("27ABCDE1234F1Z5", r.identifierValue());
        assertEquals("27", r.stateCode());
        assertEquals("Maharashtra", r.stateName());
    }

    @Test
    void createNoticeBodyAsTheWebsiteSendsIt() throws Exception {
        var r = om.readValue("""
                {"client_id":"00000000-0000-4000-8000-000000000c01","registration_id":"00000000-0000-4000-8000-000000000r01",
                 "law":"GST","document_type":"scn_73","due_date":"2027-01-15","issue_date":"2026-11-20",
                 "financial_year":"2021-22","din_or_rfn":"ZD2711260000001","ingest_channel":"manual"}
                """.replace("r01", "001"), NoticeController.CreateNoticeRequest.class);
        assertEquals(UUID.fromString("00000000-0000-4000-8000-000000000c01"), r.clientId());
        assertNotNull(r.registrationId());
        assertEquals("scn_73", r.documentType());
        assertEquals(LocalDate.of(2027, 1, 15), r.dueDate());
        assertEquals("2021-22", r.financialYear());
        assertEquals("ZD2711260000001", r.dinOrRfn());
        assertEquals("manual", r.ingestChannel());
    }

    @Test
    void lifecycleBodyAsTheWebsiteSendsIt() throws Exception {
        var r = om.readValue("{\"lifecycle_status\":\"in_progress\",\"reason\":\"started\"}", NoticeController.LifecycleRequest.class);
        assertEquals("in_progress", r.targetStatus());
        assertEquals("started", r.reason());
        assertEquals("closed", om.readValue("{\"targetStatus\":\"closed\"}", NoticeController.LifecycleRequest.class).targetStatus());
    }
}
