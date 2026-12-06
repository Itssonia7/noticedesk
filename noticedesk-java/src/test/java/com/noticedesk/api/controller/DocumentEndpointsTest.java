package com.noticedesk.api.controller;

import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.exception.AppException;
import com.noticedesk.api.exception.NotFoundException;
import com.noticedesk.api.security.AuthClaims;
import com.noticedesk.api.security.TenantContextHolder;
import com.noticedesk.api.service.AuditService;
import com.noticedesk.api.service.ocr.OcrFactory;
import com.noticedesk.api.service.ocr.OcrProvider;
import com.noticedesk.api.service.ocr.OcrResult;
import com.noticedesk.api.service.storage.StorageFactory;
import com.noticedesk.api.service.storage.StorageService;
import com.noticedesk.api.workflow.ParseAndRouteWorkflow;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * GET /v1/documents/{id}, GET /v1/documents/{id}/file and POST /v1/documents/inbox/{id}/retry-ocr.
 *
 * <p>The database is a small in-memory fake behind a mocked {@link NamedParameterJdbcTemplate}: it
 * answers only statements that filter on the caller's tenant id explicitly, so a query that relied
 * on row-level security alone would fail these tests. All ids and values are synthetic.
 */
class DocumentEndpointsTest {

    private static final String TENANT_A = "00000000-0000-4000-8000-00000000000a";
    private static final String TENANT_B = "00000000-0000-4000-8000-00000000000b";
    private static final String TENANT_FILTER = "tenant_id = CAST(:tid AS uuid)";

    private NamedParameterJdbcTemplate jdbc;
    private StorageService storage;
    private OcrProvider ocr;
    private ParseAndRouteWorkflow parseAndRoute;
    private AuditService audit;
    private DocumentController documentController;
    private MatterDocumentController matterDocumentController;

    /** document_id -> row (with tenant_id). */
    private final Map<UUID, Map<String, Object>> documents = new HashMap<>();
    /** inbox_id -> row (with tenant_id, ocr_status, s3_key ...). */
    private final Map<UUID, Map<String, Object>> inbox = new HashMap<>();
    /** Background tasks queued by retry-ocr; run explicitly by the tests. */
    private final List<Runnable> queued = new ArrayList<>();

    @BeforeEach
    void setUp() {
        jdbc = mock(NamedParameterJdbcTemplate.class);
        storage = mock(StorageService.class);
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.getStorage()).thenReturn(storage);
        ocr = mock(OcrProvider.class);
        OcrFactory ocrFactory = mock(OcrFactory.class);
        when(ocrFactory.getPrimaryProvider()).thenReturn(ocr);
        parseAndRoute = mock(ParseAndRouteWorkflow.class);
        audit = mock(AuditService.class);
        TransactionTemplate tx = new TransactionTemplate(mock(PlatformTransactionManager.class));

        when(jdbc.queryForObject(contains("set_config"), anyMap(), eq(String.class))).thenReturn("ok");
        when(jdbc.queryForList(anyString(), anyMap())).thenAnswer(inv -> queryForList(inv.getArgument(0), inv.getArgument(1)));
        when(jdbc.update(anyString(), anyMap())).thenAnswer(inv -> update(inv.getArgument(0), inv.getArgument(1)));

        documentController = new DocumentController(jdbc, new AppProperties(), storageFactory, ocrFactory,
                parseAndRoute, audit, tx);
        documentController.retryExecutor = queued::add;
        matterDocumentController = new MatterDocumentController(jdbc, audit, new AppProperties(), storageFactory, ocrFactory);

        TenantContextHolder.set(new AuthClaims("00000000-0000-4000-8000-0000000000u1", TENANT_A, null));
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    // ---- GET /v1/documents/{id} ----------------------------------------------------------

    @Test
    void documentMetadataFoundHasTheWebsiteShape() {
        UUID id = addDocument(TENANT_A, "application/pdf", "Reply annexure.pdf", "docs/key-1", "x".repeat(20_001));

        Map<String, Object> body = matterDocumentController.getDocument(id);

        assertEquals(id.toString(), body.get("document_id"));
        assertEquals("Reply annexure.pdf", body.get("filename"));
        assertEquals("application/pdf", body.get("mime_type"));
        assertEquals(1234, body.get("size_bytes"));
        assertEquals("received", body.get("lifecycle_stage"));
        assertEquals("Test User", body.get("uploaded_by_name"));
        assertEquals(Boolean.TRUE, body.get("previewable"));
        assertEquals(20_000, ((String) body.get("extracted_text")).length());
        assertEquals(Boolean.TRUE, body.get("extracted_text_truncated"));
        assertEquals("2026-01-02T03:04:05Z", body.get("uploaded_at"));
        assertNotNull(body.get("matter_id"));
        assertTrue(body.containsKey("file_hash"));
        assertTrue(body.containsKey("document_type"));
    }

    @Test
    void documentMetadataSpreadsheetIsNotPreviewableAndEmptyTextIsNull() {
        UUID id = addDocument(TENANT_A,
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "ledger.xlsx", "docs/key-2", "");

        Map<String, Object> body = matterDocumentController.getDocument(id);

        assertEquals(Boolean.FALSE, body.get("previewable"));
        assertNull(body.get("extracted_text"));
        assertEquals(Boolean.FALSE, body.get("extracted_text_truncated"));
    }

    @Test
    void documentMetadataUnknownIdIs404() {
        NotFoundException e = assertThrows(NotFoundException.class,
                () -> matterDocumentController.getDocument(UUID.randomUUID()));
        assertEquals(404, e.getHttpStatus());
    }

    @Test
    void documentMetadataOfAnotherTenantIs404() {
        UUID id = addDocument(TENANT_B, "application/pdf", "other.pdf", "docs/key-3", "text");

        assertThrows(NotFoundException.class, () -> matterDocumentController.getDocument(id));
    }

    // ---- GET /v1/documents/{id}/file -------------------------------------------------------

    @Test
    void documentFileFoundIsReadThroughStorageWithSafeName() {
        UUID id = addDocument(TENANT_A, "application/pdf", "../../etc/Reply \"draft\".pdf", "docs/key-4", "");
        when(storage.retrieve("docs/key-4")).thenReturn(new byte[]{1, 2, 3});

        ResponseEntity<byte[]> res = matterDocumentController.getDocumentFile(id, false);

        assertEquals(200, res.getStatusCode().value());
        assertArrayEquals(new byte[]{1, 2, 3}, res.getBody());
        assertEquals("application/pdf", res.getHeaders().getContentType().toString());
        String disposition = res.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION);
        assertEquals("inline; filename=\".._.._etc_Reply__draft_.pdf\"", disposition);
        assertEquals("nosniff", res.getHeaders().getFirst("X-Content-Type-Options"));
        assertEquals("private, no-store", res.getHeaders().getFirst(HttpHeaders.CACHE_CONTROL));
        verify(storage).retrieve("docs/key-4");
    }

    @Test
    void documentFileDownloadFlagAndNonPreviewableTypeAreAttachments() {
        UUID pdf = addDocument(TENANT_A, "application/pdf", "a.pdf", "docs/key-5", "");
        UUID xlsx = addDocument(TENANT_A,
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "b.xlsx", "docs/key-6", "");
        when(storage.retrieve(anyString())).thenReturn(new byte[]{9});

        assertTrue(matterDocumentController.getDocumentFile(pdf, true).getHeaders()
                .getFirst(HttpHeaders.CONTENT_DISPOSITION).startsWith("attachment;"));
        assertTrue(matterDocumentController.getDocumentFile(xlsx, false).getHeaders()
                .getFirst(HttpHeaders.CONTENT_DISPOSITION).startsWith("attachment;"));
    }

    @Test
    void documentFileUnknownIdOrMissingObjectIs404() {
        assertThrows(NotFoundException.class,
                () -> matterDocumentController.getDocumentFile(UUID.randomUUID(), false));

        UUID id = addDocument(TENANT_A, "application/pdf", "gone.pdf", "docs/key-7", "");
        when(storage.retrieve("docs/key-7")).thenThrow(new RuntimeException("object not found"));
        assertThrows(NotFoundException.class, () -> matterDocumentController.getDocumentFile(id, false));
    }

    @Test
    void documentFileOfAnotherTenantIs404AndStorageIsNotRead() {
        UUID id = addDocument(TENANT_B, "application/pdf", "other.pdf", "docs/key-8", "");

        assertThrows(NotFoundException.class, () -> matterDocumentController.getDocumentFile(id, false));
        verifyNoInteractions(storage);
    }

    @Test
    void safeFilenameKeepsOnlyPlainCharactersAndCaps120() {
        assertEquals("a_b.pdf", MatterDocumentController.safeFilename("a/b.pdf"));
        assertEquals("upload.bin", MatterDocumentController.safeFilename(""));
        assertEquals(120, MatterDocumentController.safeFilename("x".repeat(300)).length());
    }

    // ---- POST /v1/documents/inbox/{id}/retry-ocr -------------------------------------------

    @Test
    void retryOnFailedRowRunsOcrOnceAndCompletes() {
        UUID id = addInbox(TENANT_A, "failed");
        when(storage.retrieve("inbox/key")).thenReturn(new byte[]{7});
        when(ocr.process(any(), anyString(), anyString())).thenReturn(new OcrResult("notice text", 1, "stub"));

        Map<String, Object> body = documentController.retryOcr(id);

        assertEquals(Map.of("inbox_id", id.toString(), "ocr_status", "pending"), body);
        assertEquals("pending", inbox.get(id).get("ocr_status"));
        verify(audit).emit(eq(TENANT_A), anyString(), eq("ocr.retried"), eq("documents_inbox"), eq(id.toString()),
                isNull(), anyMap(), isNull());

        runQueued();

        verify(ocr, times(1)).process(any(), eq("notice.pdf"), eq("application/pdf"));
        verify(parseAndRoute).run(id, UUID.fromString(TENANT_A));
        assertEquals("completed", inbox.get(id).get("ocr_status"));
    }

    @Test
    void retryOnPendingRowIsAllowed() {
        UUID id = addInbox(TENANT_A, "pending");
        when(storage.retrieve("inbox/key")).thenReturn(new byte[]{7});
        when(ocr.process(any(), anyString(), anyString())).thenReturn(new OcrResult("t", 1, "stub"));

        documentController.retryOcr(id);
        runQueued();

        verify(ocr, times(1)).process(any(), anyString(), anyString());
    }

    @Test
    void twoRetriesOfTheSameRowStartOneOcrRun() {
        UUID id = addInbox(TENANT_A, "failed");
        when(storage.retrieve("inbox/key")).thenReturn(new byte[]{7});
        when(ocr.process(any(), anyString(), anyString())).thenReturn(new OcrResult("t", 1, "stub"));

        documentController.retryOcr(id);
        documentController.retryOcr(id);   // still 'pending': accepted, but only one run may claim the row
        assertEquals(2, queued.size());
        runQueued();

        verify(ocr, times(1)).process(any(), anyString(), anyString());
        assertEquals("completed", inbox.get(id).get("ocr_status"));
    }

    @Test
    void retryOnNonRetryableRowIsRefusedAndStartsNothing() {
        for (String status : List.of("in_progress", "completed")) {
            UUID id = addInbox(TENANT_A, status);

            AppException e = assertThrows(AppException.class, () -> documentController.retryOcr(id));
            assertEquals(422, e.getHttpStatus());
            assertTrue(e.getMessage().contains(status));
            assertEquals(status, inbox.get(id).get("ocr_status"));
        }
        assertTrue(queued.isEmpty());
        verifyNoInteractions(ocr, storage, audit);
    }

    @Test
    void retryUnknownIdIs404() {
        assertThrows(NotFoundException.class, () -> documentController.retryOcr(UUID.randomUUID()));
        assertTrue(queued.isEmpty());
    }

    @Test
    void retryOfAnotherTenantsRowIs404AndLeavesItUntouched() {
        UUID id = addInbox(TENANT_B, "failed");

        assertThrows(NotFoundException.class, () -> documentController.retryOcr(id));
        assertEquals("failed", inbox.get(id).get("ocr_status"));
        assertTrue(queued.isEmpty());
    }

    @Test
    void retryWhenTheStoredFileIsGoneMarksTheRowFailed() {
        UUID id = addInbox(TENANT_A, "failed");
        when(storage.retrieve("inbox/key")).thenThrow(new RuntimeException("object not found"));

        documentController.retryOcr(id);
        runQueued();

        verifyNoInteractions(ocr);
        assertEquals("failed", inbox.get(id).get("ocr_status"));
    }

    // ---- fake database ---------------------------------------------------------------------

    private UUID addDocument(String tenant, String mime, String filename, String key, String text) {
        UUID id = UUID.randomUUID();
        Map<String, Object> row = new HashMap<>();
        row.put("tenant_id", tenant);
        row.put("document_id", id);
        row.put("matter_id", UUID.randomUUID());
        row.put("filename", filename);
        row.put("document_type", "general");
        row.put("mime_type", mime);
        row.put("size_bytes", 1234);
        row.put("lifecycle_stage", "received");
        row.put("uploaded_at", Timestamp.from(java.time.Instant.parse("2026-01-02T03:04:05Z")));
        row.put("file_hash", "0".repeat(64));
        row.put("s3_key", key);
        row.put("text", text);
        documents.put(id, row);
        return id;
    }

    private UUID addInbox(String tenant, String status) {
        UUID id = UUID.randomUUID();
        Map<String, Object> row = new HashMap<>();
        row.put("tenant_id", tenant);
        row.put("inbox_id", id);
        row.put("ocr_status", status);
        row.put("s3_key", "inbox/key");
        row.put("original_filename", "notice.pdf");
        row.put("mime_type", "application/pdf");
        inbox.put(id, row);
        return id;
    }

    private void runQueued() {
        List<Runnable> tasks = new ArrayList<>(queued);
        queued.clear();
        tasks.forEach(Runnable::run);
    }

    private static boolean sameTenant(Map<String, Object> row, Map<String, ?> params) {
        return row != null && row.get("tenant_id").equals(params.get("tid"));
    }

    private List<Map<String, Object>> queryForList(String sql, Map<String, ?> params) {
        if (sql.contains("FROM documents d")) {
            assertTrue(sql.contains("d." + TENANT_FILTER), "document metadata query must filter by tenant");
            Map<String, Object> row = documents.get((UUID) params.get("did"));
            if (!sameTenant(row, params)) return List.of();
            int chars = (Integer) params.get("chars");
            String text = (String) row.get("text");
            Map<String, Object> out = new HashMap<>(row);
            out.put("extracted_text", text.substring(0, Math.min(chars, text.length())));
            out.put("extracted_text_length", text.length());
            out.put("uploaded_by_name", "Test User");
            return List.of(out);
        }
        if (sql.contains("SELECT filename, mime_type, s3_key FROM documents")) {
            assertTrue(sql.contains(TENANT_FILTER), "document file query must filter by tenant");
            Map<String, Object> row = documents.get((UUID) params.get("did"));
            return sameTenant(row, params) ? List.of(new HashMap<>(row)) : List.of();
        }
        if (sql.contains("UPDATE documents_inbox") && sql.contains("RETURNING")) {
            assertTrue(sql.contains(TENANT_FILTER), "retry update must filter by tenant");
            Map<String, Object> row = inbox.get((UUID) params.get("id"));
            if (!sameTenant(row, params)) return List.of();
            if (!List.of("failed", "pending").contains(row.get("ocr_status"))) return List.of();
            row.put("ocr_status", "pending");
            return List.of(new HashMap<>(row));
        }
        if (sql.contains("SELECT ocr_status FROM documents_inbox")) {
            assertTrue(sql.contains(TENANT_FILTER), "retry status lookup must filter by tenant");
            Map<String, Object> row = inbox.get((UUID) params.get("id"));
            return sameTenant(row, params) ? List.of(Map.of("ocr_status", row.get("ocr_status"))) : List.of();
        }
        throw new AssertionError("unexpected query: " + sql);
    }

    private int update(String sql, Map<String, ?> params) {
        Map<String, Object> row = inbox.get((UUID) params.get("id"));
        if (sql.contains("ocr_status = 'in_progress'")) {
            assertTrue(sql.contains(TENANT_FILTER), "OCR claim must filter by tenant");
            if (!sameTenant(row, params) || !"pending".equals(row.get("ocr_status"))) return 0;
            row.put("ocr_status", "in_progress");
            return 1;
        }
        if (row == null) return 0;
        if (sql.contains("ocr_status = 'completed'")) {
            row.put("ocr_status", "completed");
            return 1;
        }
        if (sql.contains("ocr_status = 'failed'")) {
            row.put("ocr_status", "failed");
            return 1;
        }
        throw new AssertionError("unexpected update: " + sql);
    }
}
