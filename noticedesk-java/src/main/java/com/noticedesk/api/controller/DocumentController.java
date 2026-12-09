package com.noticedesk.api.controller;

import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.exception.AppValidationException;
import com.noticedesk.api.exception.NotFoundException;
import com.noticedesk.api.security.AuthClaims;
import com.noticedesk.api.security.TenantContextHolder;
import com.noticedesk.api.service.AuditService;
import com.noticedesk.api.service.ocr.OcrFactory;
import com.noticedesk.api.service.storage.StorageFactory;
import com.noticedesk.api.workflow.ParseAndRouteWorkflow;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;

@Slf4j
@RestController
@RequestMapping("/v1")
@RequiredArgsConstructor
public class DocumentController {

    private final NamedParameterJdbcTemplate jdbc;
    private final AppProperties properties;
    private final StorageFactory storageFactory;
    private final OcrFactory ocrFactory;
    private final ParseAndRouteWorkflow parseAndRouteWorkflow;
    private final AuditService auditService;
    private final TransactionTemplate tx;

    /** Runs OCR retries off the request thread; replaced by a direct executor in tests. */
    Executor retryExecutor = ForkJoinPool.commonPool();

    @PostMapping("/documents/upload")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> uploadDocument(
            @RequestParam("file") MultipartFile file,
            @RequestParam(name = "ingest_channel", defaultValue = "web_upload") String ingestChannel) throws Exception {

        String tenantId = TenantContextHolder.getTenantId();

        // canned OCR text with a real model provider would be parsed (and later drafted) as if it were the notice
        String stubOcr = ocrFactory.stubOcrRefusal();
        if (stubOcr != null) throw new AppValidationException(stubOcr);

        long maxBytes = properties.getStorage().getMaxUploadBytes();
        if (file.getSize() > maxBytes) {
            throw new AppValidationException(
                    String.format("File size %d exceeds maximum allowed %d bytes", file.getSize(), maxBytes));
        }

        String key = UUID.randomUUID().toString();
        String contentType = file.getContentType() != null ? file.getContentType() : "application/octet-stream";
        byte[] bytes = file.getBytes();
        String fileHash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));

        storageFactory.getStorage().store(bytes, key, contentType);

        String filename = file.getOriginalFilename() != null ? file.getOriginalFilename() : "upload";

        UUID inboxId = insertInboxRecord(tenantId, filename, key, file.getSize(), fileHash, contentType, ingestChannel);

        log.info("Document uploaded: inbox_id={} filename={} tenant={}", inboxId, filename, tenantId);

        CompletableFuture.runAsync(withAppClassLoader(() -> {
            try {
                TenantContextHolder.set(new AuthClaims(null, tenantId, null));
                processOcrAndWorkflow(inboxId, tenantId, bytes, filename, contentType);
            } catch (Exception e) {
                log.error("Background OCR/Workflow execution failed for inbox_id={}: {}", inboxId, e.getMessage(), e);
            } finally {
                TenantContextHolder.clear();
            }
        }));

        return Map.of(
                "inbox_id", inboxId,
                "filename", filename,
                "ocr_status", "pending",
                "file_hash", fileHash,
                "file_size_bytes", file.getSize(),
                "status", "uploaded");
    }

    /**
     * {@code work} with the application's class loader as the thread's context class loader while it runs. The
     * background OCR / parse runs on the common ForkJoin pool, whose threads use the system class loader: in the
     * packaged jar that loader cannot see the application's classpath files (the parse prompt was "not found").
     */
    static Runnable withAppClassLoader(Runnable work) {
        ClassLoader app = DocumentController.class.getClassLoader();
        return () -> {
            Thread t = Thread.currentThread();
            ClassLoader before = t.getContextClassLoader();
            t.setContextClassLoader(app);
            try {
                work.run();
            } finally {
                t.setContextClassLoader(before);
            }
        };
    }

    /**
     * Inserts the inbox row in its own transaction with the tenant set: called from {@link #uploadDocument} in this
     * class, so a {@code @Transactional} annotation would not apply and the transaction-local tenant setting would be
     * gone before the INSERT (row-level security then refuses the row).
     */
    public UUID insertInboxRecord(String tenantId, String filename, String key, long size, String hash, String contentType, String ingestChannel) {
        return tx.execute(status -> insertInboxRow(tenantId, filename, key, size, hash, contentType, ingestChannel));
    }

    private UUID insertInboxRow(String tenantId, String filename, String key, long size, String hash, String contentType, String ingestChannel) {
        jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)",
                Map.of("tid", tenantId), String.class);

        return jdbc.queryForObject(
                """
                INSERT INTO documents_inbox
                    (tenant_id, original_filename, s3_key, file_size_bytes, file_hash, mime_type, ingest_channel, ocr_status, parse_status, routing_status)
                VALUES (:tid::uuid, :filename, :key, :size, :hash, :mime, :channel, 'pending', 'pending', 'pending')
                RETURNING inbox_id
                """,
                Map.of(
                        "tid", tenantId,
                        "filename", filename,
                        "key", key,
                        "size", size,
                        "hash", hash,
                        "mime", contentType,
                        "channel", ingestChannel != null ? ingestChannel : "web_upload"),
                UUID.class);
    }

    public void processOcrAndWorkflow(UUID inboxId, String tenantId, byte[] bytes, String filename, String contentType) {
        // Only one OCR run per row: the run starts only if it moves the row from
        // 'pending' to 'in_progress' itself. A second run scheduled for the same
        // row (an upload and a retry, or two retries) finds it already taken.
        try {
            if (!claimPendingOcr(tenantId, inboxId)) {
                log.info("OCR skipped for inbox_id={}: row is no longer pending", inboxId);
                return;
            }
        } catch (Exception e) {
            log.warn("OCR claim failed for inbox_id={}: {}", inboxId, e.getMessage());
            return;
        }
        runClaimedOcr(inboxId, tenantId, bytes, filename, contentType);
    }

    /** OCR, then parse + route, on a row this run has already moved to 'in_progress'. */
    void runClaimedOcr(UUID inboxId, String tenantId, byte[] bytes, String filename, String contentType) {
        try {
            var ocrResult = ocrFactory.getPrimaryProvider().process(bytes, filename, contentType);
            String ocrText = ocrResult.text();
            String ocrProvider = ocrResult.providerName();

            saveOcrCompleted(tenantId, inboxId, ocrText, ocrProvider);

            try {
                parseAndRouteWorkflow.run(inboxId, UUID.fromString(tenantId));
            } catch (Exception e) {
                log.error("Failed to run parse and route for inbox_id={}: {}", inboxId, e.getMessage(), e);
            }

        } catch (Exception e) {
            log.warn("OCR failed for inbox_id={}: {}", inboxId, e.getMessage());
            saveOcrFailed(tenantId, inboxId, e.getMessage());
        }
    }

    /** Moves the row from 'pending' to 'in_progress'; false when another run already did, or the row is gone. */
    public boolean claimPendingOcr(String tenantId, UUID inboxId) {
        Boolean claimed = tx.execute(status -> {
            jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)",
                    Map.of("tid", tenantId), String.class);
            int updated = jdbc.update(
                    """
                    UPDATE documents_inbox
                    SET ocr_status = 'in_progress', ocr_error = NULL, ocr_started_at = NOW()
                    WHERE inbox_id = :id AND tenant_id = CAST(:tid AS uuid) AND ocr_status = 'pending'
                    """,
                    Map.of("id", inboxId, "tid", tenantId));
            return updated == 1;
        });
        return Boolean.TRUE.equals(claimed);
    }

    // ---- POST /v1/documents/inbox/{inbox_id}/retry-ocr ----

    /**
     * Re-runs OCR (then parse + route) on an inbox row whose OCR failed or never started.
     * The row goes back to 'pending' and the background run claims it; a row already
     * 'in_progress' or 'completed' is refused, so a retry never starts a second run.
     */
    @PostMapping({"/documents/inbox/{id}/retry-ocr"})
    public Map<String, Object> retryOcr(@PathVariable UUID id) {
        String tenantId = TenantContextHolder.getTenantId();
        String userId = TenantContextHolder.getUserId();
        String stubOcr = ocrFactory.stubOcrRefusal();
        if (stubOcr != null) throw new AppValidationException(stubOcr);

        // Committed before the background run starts, so the run sees the row as 'pending'.
        Map<String, Object> row = tx.execute(status -> resetOcrForRetry(tenantId, id));

        String key = (String) row.get("s3_key");
        String filename = row.get("original_filename") != null ? (String) row.get("original_filename") : "upload";
        String contentType = row.get("mime_type") != null ? (String) row.get("mime_type") : "application/octet-stream";

        auditService.emit(tenantId, userId, "ocr.retried", "documents_inbox", id.toString(),
                null, Map.of("ocr_status", "pending"), null);

        retryExecutor.execute(withAppClassLoader(() -> {
            try {
                TenantContextHolder.set(new AuthClaims(null, tenantId, null));
                if (!claimPendingOcr(tenantId, id)) {
                    log.info("OCR retry skipped for inbox_id={}: another run has the row", id);
                    return;
                }
                byte[] bytes;
                try {
                    bytes = storageFactory.getStorage().retrieve(key);
                } catch (Exception e) {
                    log.warn("OCR retry could not read the stored file for inbox_id={}: {}", id, e.getMessage());
                    saveOcrFailed(tenantId, id, "stored file could not be read for OCR retry");
                    return;
                }
                runClaimedOcr(id, tenantId, bytes, filename, contentType);
            } catch (Exception e) {
                log.warn("OCR retry failed for inbox_id={}: {}", id, e.getMessage());
            } finally {
                TenantContextHolder.clear();
            }
        }));

        log.info("OCR retry scheduled: inbox_id={} tenant={}", id, tenantId);
        Map<String, Object> out = new HashMap<>();
        out.put("inbox_id", id.toString());
        out.put("ocr_status", "pending");
        return out;
    }

    /**
     * Puts a failed / pending row back to 'pending' and returns its storage key and name.
     * 404 for an unknown or other-tenant id; 422 for a row in any other OCR state.
     */
    Map<String, Object> resetOcrForRetry(String tenantId, UUID inboxId) {
        jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)",
                Map.of("tid", tenantId), String.class);
        List<Map<String, Object>> rows = jdbc.queryForList(
                """
                UPDATE documents_inbox
                SET ocr_status = 'pending', ocr_error = NULL
                WHERE inbox_id = :id AND tenant_id = CAST(:tid AS uuid)
                  AND ocr_status IN ('failed', 'pending')
                RETURNING inbox_id, s3_key, original_filename, mime_type
                """,
                Map.of("id", inboxId, "tid", tenantId));
        if (!rows.isEmpty()) {
            return rows.get(0);
        }
        List<Map<String, Object>> current = jdbc.queryForList(
                "SELECT ocr_status FROM documents_inbox WHERE inbox_id = :id AND tenant_id = CAST(:tid AS uuid)",
                Map.of("id", inboxId, "tid", tenantId));
        if (current.isEmpty()) {
            throw new NotFoundException("document not found");
        }
        throw new AppValidationException(
                "OCR can only be retried after it failed (status: " + current.get(0).get("ocr_status") + ")");
    }

    /** In its own transaction with the tenant set (called from this class, so {@code @Transactional} would not apply). */
    public void updateOcrStatus(String tenantId, UUID inboxId, String status, String error) {
        tx.executeWithoutResult(t -> updateOcrStatusInTx(tenantId, inboxId, status, error));
    }

    private void updateOcrStatusInTx(String tenantId, UUID inboxId, String status, String error) {
        jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)",
                Map.of("tid", tenantId), String.class);
        jdbc.update("UPDATE documents_inbox SET ocr_status = :status, ocr_error = :err WHERE inbox_id = :id",
                Map.of("status", status, "err", error != null ? error : "", "id", inboxId));
    }

    /** In its own transaction with the tenant set (called from this class, so {@code @Transactional} would not apply). */
    public void saveOcrCompleted(String tenantId, UUID inboxId, String ocrText, String ocrProvider) {
        tx.executeWithoutResult(t -> saveOcrCompletedInTx(tenantId, inboxId, ocrText, ocrProvider));
    }

    private void saveOcrCompletedInTx(String tenantId, UUID inboxId, String ocrText, String ocrProvider) {
        jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)",
                Map.of("tid", tenantId), String.class);
        jdbc.update(
                """
                UPDATE documents_inbox
                SET ocr_text = :text, ocr_provider_used = :provider, ocr_status = 'completed',
                    ocr_completed_at = NOW()
                WHERE inbox_id = :id
                """,
                Map.of("text", ocrText, "provider", ocrProvider, "id", inboxId));
    }

    /** In its own transaction with the tenant set (called from this class, so {@code @Transactional} would not apply). */
    public void saveOcrFailed(String tenantId, UUID inboxId, String error) {
        tx.executeWithoutResult(t -> saveOcrFailedInTx(tenantId, inboxId, error));
    }

    private void saveOcrFailedInTx(String tenantId, UUID inboxId, String error) {
        jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)",
                Map.of("tid", tenantId), String.class);
        jdbc.update("UPDATE documents_inbox SET ocr_status = 'failed', ocr_error = :err WHERE inbox_id = :id",
                Map.of("err", error != null ? error : "OCR failed", "id", inboxId));
    }

    @GetMapping({"/inbox", "/documents/inbox"})
    @Transactional
    public Map<String, Object> listInbox(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "50") int page_size) {

        String tenantId = TenantContextHolder.getTenantId();

        jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)",
                Map.of("tid", tenantId), String.class);

        int offset = (page - 1) * page_size;

        List<Map<String, Object>> items = jdbc.queryForList(
                """
                SELECT di.inbox_id, di.original_filename, di.file_size_bytes, di.page_count,
                       di.mime_type, di.ocr_status, di.ocr_provider_used, di.ocr_error,
                       di.ingest_channel, di.parse_status, di.parse_attempts, di.parse_error,
                       di.routing_status, di.routing_error,
                       di.routing_anomaly_details, di.parsed_to_notice_id,
                       c.legal_name AS matched_client_name,
                       CASE
                         WHEN r.registration_type = 'GST' THEN COALESCE(r.state_name, r.state_code) || ' GST'
                         WHEN r.registration_type = 'IT' THEN 'Income Tax'
                         ELSE NULL
                       END AS matched_registration_label,
                       n.document_type,
                       n.parse_confidence,
                       di.uploaded_at
                FROM documents_inbox di
                LEFT JOIN notices n ON n.notice_id = di.parsed_to_notice_id
                LEFT JOIN clients c ON c.client_id = n.client_id
                LEFT JOIN client_registrations r ON r.registration_id = n.registration_id
                ORDER BY di.uploaded_at DESC
                LIMIT :limit OFFSET :offset
                """,
                Map.of("limit", page_size, "offset", offset));

        Integer total = jdbc.queryForObject(
                "SELECT COUNT(*)::int FROM documents_inbox",
                Map.of(),
                Integer.class);

        return Map.of(
                "items", items,
                "total", total != null ? total : items.size(),
                "page", page,
                "page_size", page_size);
    }

    @GetMapping({"/inbox/{id}/ocr", "/documents/inbox/{id}/ocr"})
    @Transactional
    public Map<String, Object> getInboxOcr(@PathVariable UUID id) {
        String tenantId = TenantContextHolder.getTenantId();

        jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)",
                Map.of("tid", tenantId), String.class);

        var rows = jdbc.queryForList(
                """
                SELECT inbox_id, ocr_status, ocr_text,
                       ocr_provider_used, page_count, ocr_error
                FROM documents_inbox WHERE inbox_id = :id
                """,
                Map.of("id", id));

        if (rows.isEmpty()) {
            throw new NotFoundException("Inbox item not found: " + id);
        }

        return new HashMap<>(rows.get(0));
    }
}
