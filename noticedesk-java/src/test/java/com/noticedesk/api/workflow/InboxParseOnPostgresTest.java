package com.noticedesk.api.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.agent.DocumentParsingAgent;
import com.noticedesk.api.agent.NoticeRoutingAgent;
import com.noticedesk.api.service.AuditService;
import com.noticedesk.api.service.IdentityService;
import com.noticedesk.api.service.embedding.EmbeddingService;
import com.noticedesk.api.service.embedding.StubEmbeddingProvider;
import com.noticedesk.api.service.llm.LlmTransientException;
import com.noticedesk.api.service.rag.RagStoreService;
import com.noticedesk.api.testsupport.PostgresRig;
import com.noticedesk.api.worker.InboxProcessingWorker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * One upload is parsed by the model exactly once and becomes exactly one notice, on a real Postgres (transactions,
 * foreign keys and row-level security as in the app; skipped unless {@code NOTICEDESK_TEST_PG_URL} is set, see
 * {@link PostgresRig}).
 *
 * <p>Before the fix the worker indexed the routed notice's text inside its routing transaction with
 * {@code evidence_chunks.document_id} = the inbox id; the foreign key to {@code documents} refused it, the swallowed
 * error left the Postgres transaction aborted, the commit rolled everything back, and the row was parsed again every
 * 15 seconds.
 */
class InboxParseOnPostgresTest {

    static final String GSTIN = "27AAACZ1111Q1Z5";   // synthetic
    static final String PAN = "AAACZ1111Q";

    PostgresRig pg;
    UUID tenant;
    final AtomicInteger parseCalls = new AtomicInteger();
    Function<DocumentParsingAgent.ParseInput, DocumentParsingAgent.ParsedDocument> parseBehaviour;
    InboxParseService service;

    @BeforeEach
    void setUp() {
        pg = PostgresRig.start();
        tenant = pg.createTenant("Synthetic Firm");
        pg.inTenant(tenant, () -> {
            UUID client = pg.jdbc.queryForObject("""
                    INSERT INTO clients (tenant_id, pan, legal_name) VALUES (:t, :pan, 'Zeta Synthetic Traders Pvt Ltd')
                    RETURNING client_id""", Map.of("t", tenant, "pan", PAN), UUID.class);
            pg.jdbc.update("""
                    INSERT INTO client_registrations (tenant_id, client_id, registration_type, identifier_value, state_code)
                    VALUES (:t, :c, 'GST', :g, '27')""", Map.of("t", tenant, "c", client, "g", GSTIN));
            return null;
        });
        parseBehaviour = in -> parsedWithGstin();
        DocumentParsingAgent agent = new DocumentParsingAgent(null, null, null, null) {
            @Override
            public ParsedDocument parseDocument(ParseInput input, UUID tenantId) {
                parseCalls.incrementAndGet();
                return parseBehaviour.apply(input);
            }
        };
        ObjectMapper om = new ObjectMapper();
        AuditService audit = new AuditService(pg.jdbc, om);
        RagStoreService rag = new RagStoreService(pg.jdbc, new EmbeddingService(), new StubEmbeddingProvider());
        service = new InboxParseService(pg.jdbc, pg.tx, agent, new NoticeRoutingAgent(new IdentityService(pg.jdbc), audit, om),
                rag, audit, om);
    }

    @AfterEach
    void tearDown() {
        if (pg != null) pg.close();
    }

    static DocumentParsingAgent.ParsedDocument parsedWithGstin() {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("document_type", "ASMT-10");
        p.put("law", "GST");
        p.put("pans_extracted", List.of());
        p.put("gstins_extracted", List.of(Map.of("value", GSTIN, "location", "header", "state_code", "27")));
        p.put("financial_year", "2021-22");
        p.put("issues", List.of());
        p.put("documents_required", List.of());
        p.put("parse_confidence", 0.9);
        p.put("fields_needing_review", List.of());
        return new DocumentParsingAgent.ParsedDocument(p, "v1", "fake-model", "fake", 100, 50);
    }

    UUID insertOcrDoneInboxRow() {
        return pg.inTenant(tenant, () -> pg.jdbc.queryForObject("""
                INSERT INTO documents_inbox (tenant_id, original_filename, file_hash, file_size_bytes, s3_key, ingest_channel,
                                             ocr_status, ocr_text, ocr_provider_used, page_count)
                VALUES (:t, 'notice.pdf', :h, 100, 'k', 'web_upload', 'completed',
                        'FORM GST ASMT-10. GSTIN ' || :g || '. Synthetic scrutiny notice for FY 2021-22. Tax short paid.',
                        'local', 1)
                RETURNING inbox_id""", Map.of("t", tenant, "h", "a".repeat(64), "g", GSTIN), UUID.class));
    }

    Map<String, Object> inboxRow(UUID id) {
        return pg.inTenant(tenant, () -> pg.jdbc.queryForMap(
                "SELECT parse_status, routing_status, parse_attempts, parse_error, parsed_to_notice_id FROM documents_inbox WHERE inbox_id = :id",
                Map.of("id", id)));
    }

    int count(String sql, Map<String, Object> p) {
        return pg.inTenant(tenant, () -> pg.jdbc.queryForObject(sql, p, Integer.class));
    }

    @Test
    void oneUploadIsParsedOnceAndBecomesOneNoticeWithEvidenceIndexed() {
        UUID inbox = insertOcrDoneInboxRow();
        InboxProcessingWorker worker = new InboxProcessingWorker(pg.jdbc, service);

        // the inline path right after OCR, then the worker ticks several times
        assertEquals(InboxParseService.Outcome.ROUTED, service.process(tenant, inbox));
        worker.processPendingDocuments();
        worker.processPendingDocuments();
        worker.processPendingDocuments();

        assertEquals(1, parseCalls.get(), "exactly one paid parse call per upload");
        Map<String, Object> row = inboxRow(inbox);
        assertEquals("completed", row.get("parse_status"));
        assertEquals("routed", row.get("routing_status"));
        assertEquals(1, ((Number) row.get("parse_attempts")).intValue());
        assertNotNull(row.get("parsed_to_notice_id"));
        assertEquals(1, count("SELECT COUNT(*)::int FROM notices WHERE source_inbox_id = :id", Map.of("id", inbox)));
        assertTrue(count("SELECT COUNT(*)::int FROM evidence_chunks WHERE source_inbox_id = :id AND document_id IS NULL",
                Map.of("id", inbox)) > 0, "the notice text is indexed against the inbox row, not a documents id");
    }

    @Test
    void theWorkerAloneAlsoParsesOnce() {
        UUID inbox = insertOcrDoneInboxRow();
        InboxProcessingWorker worker = new InboxProcessingWorker(pg.jdbc, service);
        for (int i = 0; i < 4; i++) worker.processPendingDocuments();
        assertEquals(1, parseCalls.get());
        assertEquals("routed", inboxRow(inbox).get("routing_status"));
    }

    @Test
    void anEvidenceIndexingFailureNeverRollsBackTheRouting() {
        UUID inbox = insertOcrDoneInboxRow();
        // an indexer that always fails at the database (the old bug: a foreign-key violation in the insert)
        RagStoreService failing = new RagStoreService(pg.jdbc, new EmbeddingService(), new StubEmbeddingProvider()) {
            @Override
            public List<com.noticedesk.api.model.rag.EvidenceChunk> indexInboxNotice(UUID t, UUID m, UUID i, String f, String c, String d) {
                return indexEvidenceDocumentStrict(t, m, UUID.randomUUID(), f, c, d);
            }

            List<com.noticedesk.api.model.rag.EvidenceChunk> indexEvidenceDocumentStrict(UUID t, UUID m, UUID bogus, String f, String c, String d) {
                pg.jdbc.update("INSERT INTO evidence_chunks (tenant_id, matter_id, document_id, content) VALUES (:t, :m, :d, 'x')",
                        Map.of("t", t, "m", m, "d", bogus));
                return List.of();
            }
        };
        ObjectMapper om = new ObjectMapper();
        AuditService audit = new AuditService(pg.jdbc, om);
        InboxParseService withFailingIndex = new InboxParseService(pg.jdbc, pg.tx,
                new DocumentParsingAgent(null, null, null, null) {
                    @Override
                    public ParsedDocument parseDocument(ParseInput input, UUID tenantId) {
                        parseCalls.incrementAndGet();
                        return parsedWithGstin();
                    }
                }, new NoticeRoutingAgent(new IdentityService(pg.jdbc), audit, om), failing, audit, om);

        assertEquals(InboxParseService.Outcome.ROUTED, withFailingIndex.process(tenant, inbox));
        new InboxProcessingWorker(pg.jdbc, withFailingIndex).processPendingDocuments();
        assertEquals(1, parseCalls.get());
        assertEquals("routed", inboxRow(inbox).get("routing_status"));
        assertEquals(1, count("SELECT COUNT(*)::int FROM notices WHERE source_inbox_id = :id", Map.of("id", inbox)));
    }

    @Test
    void aRowIsNeverParsedMoreThanTheAttemptLimitAndThenShowsWhy() {
        UUID inbox = insertOcrDoneInboxRow();
        parseBehaviour = in -> {
            throw new LlmTransientException("synthetic overload");
        };
        InboxProcessingWorker worker = new InboxProcessingWorker(pg.jdbc, service);
        service.process(tenant, inbox);
        for (int i = 0; i < 10; i++) worker.processPendingDocuments();

        assertEquals(InboxParseService.MAX_PARSE_ATTEMPTS, parseCalls.get());
        Map<String, Object> row = inboxRow(inbox);
        assertEquals("failed", row.get("parse_status"));
        assertEquals(InboxParseService.MAX_PARSE_ATTEMPTS, ((Number) row.get("parse_attempts")).intValue());
        assertTrue(String.valueOf(row.get("parse_error")).contains("synthetic overload"), String.valueOf(row.get("parse_error")));
    }

    @Test
    void aPermanentParseErrorFailsAtOnceWithItsReason() {
        UUID inbox = insertOcrDoneInboxRow();
        parseBehaviour = in -> {
            throw new IllegalStateException("model answered with something unusable");
        };
        assertEquals(InboxParseService.Outcome.PARSE_FAILED, service.process(tenant, inbox));
        new InboxProcessingWorker(pg.jdbc, service).processPendingDocuments();
        assertEquals(1, parseCalls.get());
        Map<String, Object> row = inboxRow(inbox);
        assertEquals("failed", row.get("parse_status"));
        assertTrue(String.valueOf(row.get("parse_error")).contains("unusable"));
    }

    @Test
    void theInlinePathAfterOcrParsesOnceAndTheWorkerDoesNotParseAgain() throws Exception {
        // an upload row before OCR, then the controller's background step: OCR, then parse + route inline
        UUID inbox = pg.inTenant(tenant, () -> pg.jdbc.queryForObject("""
                INSERT INTO documents_inbox (tenant_id, original_filename, file_hash, file_size_bytes, s3_key, ingest_channel)
                VALUES (:t, 'notice.pdf', :h, 100, 'k', 'web_upload') RETURNING inbox_id""",
                Map.of("t", tenant, "h", "b".repeat(64)), UUID.class));
        com.noticedesk.api.service.ocr.OcrFactory ocr = org.mockito.Mockito.mock(com.noticedesk.api.service.ocr.OcrFactory.class);
        org.mockito.Mockito.when(ocr.getPrimaryProvider()).thenReturn(new com.noticedesk.api.service.ocr.OcrProvider() {
            public String getName() { return "local"; }
            public com.noticedesk.api.service.ocr.OcrResult process(byte[] b, String f, String m) {
                return new com.noticedesk.api.service.ocr.OcrResult("FORM GST ASMT-10 GSTIN " + GSTIN + " synthetic text", 1, "local");
            }
        });
        ObjectMapper om = new ObjectMapper();
        com.noticedesk.api.controller.DocumentController controller = new com.noticedesk.api.controller.DocumentController(
                pg.jdbc, new com.noticedesk.api.config.AppProperties(), null, ocr, new ParseAndRouteWorkflow(service),
                new AuditService(pg.jdbc, om), pg.tx);

        com.noticedesk.api.security.TenantContextHolder.set(new com.noticedesk.api.security.AuthClaims(null, tenant.toString(), null));
        try {
            controller.processOcrAndWorkflow(inbox, tenant.toString(), new byte[]{1}, "notice.pdf", "application/pdf");
        } finally {
            com.noticedesk.api.security.TenantContextHolder.clear();
        }
        assertEquals(1, parseCalls.get(), "the inline parse ran (it used to find no row: parse_route.inbox_missing)");
        assertEquals("routed", inboxRow(inbox).get("routing_status"));

        InboxProcessingWorker worker = new InboxProcessingWorker(pg.jdbc, service);
        worker.processPendingDocuments();
        worker.processPendingDocuments();
        assertEquals(1, parseCalls.get(), "the worker finds nothing left to parse");
        assertEquals(1, count("SELECT COUNT(*)::int FROM notices WHERE source_inbox_id = :id", Map.of("id", inbox)));
    }

    @Test
    void theOldEvidenceInsertViolatesTheForeignKey() {
        // documents the root cause: an inbox id is not a documents id
        UUID inbox = insertOcrDoneInboxRow();
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () -> pg.inTenant(tenant, () ->
                pg.jdbc.update("INSERT INTO evidence_chunks (tenant_id, document_id, content) VALUES (:t, :d, 'x')",
                        Map.of("t", tenant, "d", inbox))));
    }
}
