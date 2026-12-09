package com.noticedesk.api.controller;

import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.exception.AppValidationException;
import com.noticedesk.api.exception.NotFoundException;
import com.noticedesk.api.service.ocr.OcrFactory;
import com.noticedesk.api.service.storage.StorageFactory;
import com.noticedesk.api.service.AuditService;
import com.noticedesk.api.security.TenantContextHolder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.HashMap;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Set;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Slf4j
@RestController
@RequestMapping("/v1")
@RequiredArgsConstructor
public class MatterDocumentController {

    private final NamedParameterJdbcTemplate jdbc;
    private final AuditService auditService;
    private final AppProperties properties;
    private final StorageFactory storageFactory;
    private final OcrFactory ocrFactory;

    // ---- POST /v1/matters/{matter_id}/documents ----

    @PostMapping("/matters/{matter_id}/documents")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public Map<String, Object> uploadDocument(
            @PathVariable UUID matter_id,
            @RequestParam("file") MultipartFile file,
            @RequestParam(required = false) String document_type) throws Exception {

        String tenantId = TenantContextHolder.getTenantId();
        String userId = TenantContextHolder.getUserId();

        jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)",
                Map.of("tid", tenantId), String.class);

        // Verify matter exists
        var matterRows = jdbc.queryForList(
                "SELECT matter_id FROM matters WHERE matter_id = :mid AND tenant_id = CAST(:tid AS uuid)",
                Map.of("mid", matter_id, "tid", tenantId));
        if (matterRows.isEmpty()) {
            throw new NotFoundException("Matter not found: " + matter_id);
        }

        long maxBytes = properties.getStorage().getMaxUploadBytes();
        if (file.getSize() > maxBytes) {
            throw new AppValidationException(
                    String.format("File size %d exceeds maximum allowed %d bytes", file.getSize(), maxBytes));
        }

        byte[] bytes = file.getBytes();
        String key = UUID.randomUUID().toString();
        String contentType = file.getContentType() != null ? file.getContentType() : "application/octet-stream";
        String filename = file.getOriginalFilename() != null ? file.getOriginalFilename() : "document";
        String dtype = document_type != null ? document_type : "general";

        storageFactory.getStorage().store(bytes, key, contentType);

        Map<String, Object> insertParams = new HashMap<>();
        insertParams.put("tid", tenantId);
        insertParams.put("mid", matter_id);
        insertParams.put("fname", filename);
        insertParams.put("key", key);
        insertParams.put("size", file.getSize());
        insertParams.put("mime", contentType);
        insertParams.put("dtype", dtype);
        insertParams.put("uid", userId);
        UUID documentId = jdbc.queryForObject(
                """
                INSERT INTO documents (tenant_id, matter_id, filename, s3_key, size_bytes, mime_type, document_type,
                                       lifecycle_stage, uploaded_by_user_id)
                VALUES (CAST(:tid AS uuid), :mid, :fname, :key, :size, :mime, :dtype, 'received', CAST(:uid AS uuid))
                RETURNING document_id
                """,
                insertParams,
                UUID.class);

        log.info("Matter document uploaded: doc_id={} matter_id={} tenant={}", documentId, matter_id, tenantId);

        // Trigger OCR inline (never the stub's canned text while a real AI provider could draft from it)
        try {
            String stubOcr = ocrFactory.stubOcrRefusal();
            if (stubOcr != null) throw new IllegalStateException(stubOcr);
            String extractedText = ocrFactory.getPrimaryProvider().process(bytes, filename, contentType).text();

            jdbc.update(
                    "UPDATE documents SET extracted_text = :text WHERE document_id = :did",
                    Map.of("text", extractedText, "did", documentId));

        } catch (Exception e) {
            log.warn("OCR failed for document_id={}: {}", documentId, e.getMessage());
        }

        auditService.emit(tenantId, userId, "document.uploaded", "documents", documentId.toString(),
                null, Map.of("matter_id", matter_id.toString(), "filename", filename), 1);

        return Map.of(
                "document_id", documentId,
                "matter_id", matter_id,
                "filename", filename,
                "document_type", dtype,
                "lifecycle_stage", "received");
    }

    // ---- GET /v1/matters/{matter_id}/documents ----

    /**
     * The matter's documents as {@code {documents: [...], total}} (the shape of the other list routes, e.g. drafts),
     * oldest first; deleted documents are left out. An unknown or other firm's matter is a 404.
     */
    @GetMapping("/matters/{matter_id}/documents")
    @Transactional
    public Map<String, Object> listDocuments(@PathVariable UUID matter_id) {
        String tenantId = TenantContextHolder.getTenantId();

        jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)",
                Map.of("tid", tenantId), String.class);

        // Verify matter exists
        var matterRows = jdbc.queryForList(
                "SELECT matter_id FROM matters WHERE matter_id = :mid AND tenant_id = CAST(:tid AS uuid)",
                Map.of("mid", matter_id, "tid", tenantId));
        if (matterRows.isEmpty()) {
            throw new NotFoundException("Matter not found: " + matter_id);
        }

        List<Map<String, Object>> rows = jdbc.queryForList(
                """
                SELECT d.document_id, d.filename, d.document_type, d.mime_type, d.size_bytes, d.lifecycle_stage,
                       LEFT(COALESCE(d.extracted_text,''), 200) AS excerpt, d.uploaded_at,
                       u.name AS uploaded_by_name
                FROM documents d
                LEFT JOIN users u ON u.user_id = d.uploaded_by_user_id
                WHERE d.matter_id = :mid AND d.deleted_at IS NULL
                ORDER BY d.uploaded_at ASC
                """,
                Map.of("mid", matter_id));

        List<Map<String, Object>> documents = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> d = new HashMap<>(r);
            d.put("document_id", String.valueOf(r.get("document_id")));
            d.put("uploaded_at", r.get("uploaded_at") != null ? r.get("uploaded_at").toString() : null);
            documents.add(d);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("documents", documents);
        out.put("total", documents.size());
        return out;
    }

    // ---- PATCH /v1/documents/{id} ----

    @PatchMapping("/documents/{id}")
    @Transactional
    public Map<String, Object> updateDocument(
            @PathVariable UUID id,
            @RequestBody Map<String, Object> body) {

        String tenantId = TenantContextHolder.getTenantId();
        String userId = TenantContextHolder.getUserId();

        jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)",
                Map.of("tid", tenantId), String.class);

        var docRows = jdbc.queryForList(
                "SELECT document_id FROM documents WHERE document_id = :did AND deleted_at IS NULL",
                Map.of("did", id));
        if (docRows.isEmpty()) {
            throw new NotFoundException("Document not found: " + id);
        }

        Map<String, Object> params = new HashMap<>();
        params.put("did", id);
        List<String> setClauses = new java.util.ArrayList<>();

        if (body.containsKey("document_type")) {
            setClauses.add("document_type = :document_type");
            params.put("document_type", body.get("document_type"));
        }
        if (body.containsKey("lifecycle_stage")) {
            setClauses.add("lifecycle_stage = :lifecycle_stage");
            params.put("lifecycle_stage", body.get("lifecycle_stage"));
        }

        if (setClauses.isEmpty()) {
            throw new AppValidationException("No valid fields to update");
        }

        jdbc.update("UPDATE documents SET " + String.join(", ", setClauses) + " WHERE document_id = :did", params);

        auditService.emit(tenantId, userId, "document.updated", "documents", id.toString(),
                null, body, 1);

        log.info("Document updated: doc_id={} tenant={}", id, tenantId);

        var updated = jdbc.queryForList(
                "SELECT document_id, filename, document_type, lifecycle_stage FROM documents WHERE document_id = :did",
                Map.of("did", id));
        return new HashMap<>(updated.get(0));
    }

    // ---- GET /v1/documents/{id} : metadata + extracted-text excerpt (preview drawer) ----

    /** Types the browser can show inline in the preview drawer; others are served as a download. */
    static final Set<String> INLINE_PREVIEW_MIME =
            Set.of("application/pdf", "image/jpeg", "image/png", "text/plain", "text/csv");
    /** Characters of extracted text returned for the "Extracted text" tab. */
    static final int PREVIEW_TEXT_CHARS = 20_000;

    @GetMapping("/documents/{id}")
    @Transactional(readOnly = true)
    public Map<String, Object> getDocument(@PathVariable UUID id) {
        String tenantId = TenantContextHolder.getTenantId();

        jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)",
                Map.of("tid", tenantId), String.class);

        List<Map<String, Object>> rows = jdbc.queryForList(
                """
                SELECT d.document_id, d.matter_id, d.filename, d.document_type,
                       d.mime_type, d.size_bytes, d.lifecycle_stage,
                       d.uploaded_at, d.file_hash,
                       LEFT(COALESCE(d.extracted_text, ''), :chars) AS extracted_text,
                       LENGTH(COALESCE(d.extracted_text, '')) AS extracted_text_length,
                       u.name AS uploaded_by_name
                FROM documents d
                LEFT JOIN users u ON u.user_id = d.uploaded_by_user_id
                WHERE d.document_id = :did
                  AND d.tenant_id = CAST(:tid AS uuid)
                  AND d.deleted_at IS NULL
                """,
                Map.of("did", id, "tid", tenantId, "chars", PREVIEW_TEXT_CHARS));
        if (rows.isEmpty()) {
            throw new NotFoundException("document not found");
        }
        Map<String, Object> row = rows.get(0);
        String mime = row.get("mime_type") != null ? row.get("mime_type").toString().toLowerCase(Locale.ROOT) : "";
        String text = (String) row.get("extracted_text");
        long textLength = row.get("extracted_text_length") instanceof Number n ? n.longValue() : 0L;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("document_id", String.valueOf(row.get("document_id")));
        out.put("matter_id", row.get("matter_id") != null ? row.get("matter_id").toString() : null);
        out.put("filename", row.get("filename"));
        out.put("document_type", row.get("document_type"));
        out.put("mime_type", row.get("mime_type"));
        out.put("size_bytes", row.get("size_bytes"));
        out.put("lifecycle_stage", row.get("lifecycle_stage"));
        out.put("uploaded_at", isoTimestamp(row.get("uploaded_at")));
        out.put("uploaded_by_name", row.get("uploaded_by_name"));
        out.put("file_hash", row.get("file_hash"));
        out.put("previewable", INLINE_PREVIEW_MIME.contains(mime));
        out.put("extracted_text", text == null || text.isEmpty() ? null : text);
        out.put("extracted_text_truncated", textLength > PREVIEW_TEXT_CHARS);
        return out;
    }

    // ---- GET /v1/documents/{id}/file : the stored file ----

    /**
     * Streams the stored file through the storage service, using the key saved on the
     * document row (never a path built from the request). Inline for previewable types
     * unless {@code ?download=1}.
     */
    @GetMapping("/documents/{id}/file")
    @Transactional(readOnly = true)
    public ResponseEntity<byte[]> getDocumentFile(
            @PathVariable UUID id,
            @RequestParam(name = "download", defaultValue = "false") boolean download) {
        String tenantId = TenantContextHolder.getTenantId();

        jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)",
                Map.of("tid", tenantId), String.class);

        List<Map<String, Object>> rows = jdbc.queryForList(
                """
                SELECT filename, mime_type, s3_key FROM documents
                WHERE document_id = :did
                  AND tenant_id = CAST(:tid AS uuid)
                  AND deleted_at IS NULL
                """,
                Map.of("did", id, "tid", tenantId));
        if (rows.isEmpty() || rows.get(0).get("s3_key") == null) {
            throw new NotFoundException("document not found");
        }
        Map<String, Object> row = rows.get(0);

        byte[] payload;
        try {
            payload = storageFactory.getStorage().retrieve((String) row.get("s3_key"));
        } catch (Exception e) {
            log.warn("document_file_missing document_id={} error={}", id, e.getMessage());
            throw new NotFoundException("stored file not found for this document");
        }

        String mime = row.get("mime_type") != null
                ? row.get("mime_type").toString().toLowerCase(Locale.ROOT)
                : "application/octet-stream";
        MediaType mediaType;
        try {
            mediaType = MediaType.parseMediaType(mime);
        } catch (Exception e) {
            mediaType = MediaType.APPLICATION_OCTET_STREAM;
        }
        String disposition = INLINE_PREVIEW_MIME.contains(mime) && !download ? "inline" : "attachment";
        String filename = safeFilename(row.get("filename") != null ? row.get("filename").toString() : "document");

        return ResponseEntity.ok()
                .contentType(mediaType)
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition + "; filename=\"" + filename + "\"")
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .body(payload);
    }

    /** Letters, digits, '.', '_' and '-' only (anything else becomes '_'), at most 120 characters. */
    static String safeFilename(String name) {
        StringBuilder sb = new StringBuilder();
        for (char ch : name.toCharArray()) {
            sb.append(Character.isLetterOrDigit(ch) && ch < 128 || ch == '.' || ch == '_' || ch == '-' ? ch : '_');
            if (sb.length() == 120) break;
        }
        return sb.isEmpty() ? "upload.bin" : sb.toString();
    }

    private static String isoTimestamp(Object value) {
        if (value == null) return null;
        if (value instanceof java.sql.Timestamp ts) return ts.toInstant().toString();
        if (value instanceof java.time.OffsetDateTime odt) return odt.toString();
        return value.toString();
    }

    // ---- DELETE /v1/documents/{id} ----

    @DeleteMapping("/documents/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    public void deleteDocument(@PathVariable UUID id) {
        String tenantId = TenantContextHolder.getTenantId();
        String userId = TenantContextHolder.getUserId();

        jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)",
                Map.of("tid", tenantId), String.class);

        var docRows = jdbc.queryForList(
                "SELECT document_id FROM documents WHERE document_id = :did AND deleted_at IS NULL",
                Map.of("did", id));
        if (docRows.isEmpty()) {
            throw new NotFoundException("Document not found: " + id);
        }

        jdbc.update(
                "UPDATE documents SET deleted_at = NOW() WHERE document_id = :did",
                Map.of("did", id));

        auditService.emit(tenantId, userId, "document.deleted", "documents", id.toString(),
                null, Map.of(), 1);

        log.info("Document soft-deleted: doc_id={} tenant={}", id, tenantId);
    }
}
