package com.noticedesk.api.controller;

import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.security.AuthClaims;
import com.noticedesk.api.security.TenantContextHolder;
import com.noticedesk.api.service.AuditService;
import com.noticedesk.api.service.ocr.OcrFactory;
import com.noticedesk.api.service.storage.StorageFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * GET /v1/matters/{id}/documents answers {documents: [...], total} like the other list routes (the website's
 * Documents tab reads res.documents; a bare array crashed the page). An empty matter is an empty list, not an error.
 */
class MatterDocumentsListShapeTest {

    private static final String TENANT = "00000000-0000-4000-8000-00000000000a";
    private static final UUID MATTER = UUID.fromString("00000000-0000-4000-8000-0000000000d1");

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    private static MatterDocumentController controller(NamedParameterJdbcTemplate jdbc) {
        return new MatterDocumentController(jdbc, mock(AuditService.class), new AppProperties(), mock(StorageFactory.class),
                mock(OcrFactory.class));
    }

    private static NamedParameterJdbcTemplate db(List<Map<String, Object>> docs) {
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        when(jdbc.queryForObject(contains("set_config"), anyMap(), eq(String.class))).thenReturn("ok");
        when(jdbc.queryForList(contains("FROM matters"), anyMap())).thenReturn(List.of(Map.of("matter_id", MATTER)));
        when(jdbc.queryForList(contains("FROM documents d"), anyMap())).thenReturn(docs);
        return jdbc;
    }

    @Test
    void anEmptyMatterIsAnEmptyListInAnObject() {
        TenantContextHolder.set(new AuthClaims(null, TENANT, null));
        Map<String, Object> out = controller(db(List.of())).listDocuments(MATTER);
        assertEquals(List.of(), out.get("documents"));
        assertEquals(0, out.get("total"));
    }

    @Test
    void documentsAreListedUnderDocumentsWithTheTotal() {
        Map<String, Object> row = new HashMap<>();
        row.put("document_id", UUID.randomUUID());
        row.put("filename", "ledger.pdf");
        row.put("uploaded_at", OffsetDateTime.parse("2026-01-02T03:04:05Z"));
        row.put("uploaded_by_name", "Synthetic Partner");
        TenantContextHolder.set(new AuthClaims(null, TENANT, null));
        Map<String, Object> out = controller(db(List.of(row))).listDocuments(MATTER);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> docs = (List<Map<String, Object>>) out.get("documents");
        assertEquals(1, out.get("total"));
        assertEquals("ledger.pdf", docs.get(0).get("filename"));
        assertEquals("Synthetic Partner", docs.get(0).get("uploaded_by_name"));
        assertInstanceOf(String.class, docs.get(0).get("document_id"));
    }
}
