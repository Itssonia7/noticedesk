package com.noticedesk.api.controller;

import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.service.AuditService;
import com.noticedesk.api.service.ocr.OcrFactory;
import com.noticedesk.api.service.storage.StorageFactory;
import com.noticedesk.api.workflow.ParseAndRouteWorkflow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * The inbox row of an upload and the OCR result are written with the tenant set in the SAME transaction.
 *
 * <p>On a real Postgres POST /v1/documents/upload answered 500 "new row violates row-level security policy for table
 * documents_inbox": {@code insertInboxRecord} was {@code @Transactional} but called from inside its own class, so no
 * transaction existed, the transaction-local {@code set_config('app.current_tenant', ..., true)} ended with its own
 * statement and the INSERT ran with no tenant. The OCR result writes ({@code saveOcrCompleted} / {@code saveOcrFailed})
 * had the same mistake and silently updated no row. Synthetic values only.
 */
class InboxWritesInTransactionTest {

    private static final String TENANT = "00000000-0000-4000-8000-00000000000a";

    /** Counts open transactions; every statement records whether one was open when it ran. */
    static final class RecordingTxManager implements PlatformTransactionManager {
        int open;

        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            open++;
            return new SimpleTransactionStatus(true);
        }

        @Override
        public void commit(TransactionStatus status) {
            open--;
        }

        @Override
        public void rollback(TransactionStatus status) {
            open--;
        }
    }

    private final RecordingTxManager txm = new RecordingTxManager();
    private final List<String> statementsOutsideTx = new ArrayList<>();
    private final List<String> statements = new ArrayList<>();
    private NamedParameterJdbcTemplate jdbc;
    private DocumentController controller;

    @BeforeEach
    void setUp() {
        jdbc = mock(NamedParameterJdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), anyMap(), eq(String.class))).thenAnswer(inv -> record(inv.getArgument(0), "ok"));
        when(jdbc.queryForObject(anyString(), anyMap(), eq(UUID.class))).thenAnswer(inv -> record(inv.getArgument(0), UUID.randomUUID()));
        when(jdbc.update(anyString(), anyMap())).thenAnswer(inv -> record(inv.getArgument(0), 1));
        controller = new DocumentController(jdbc, new AppProperties(), mock(StorageFactory.class), mock(OcrFactory.class),
                mock(ParseAndRouteWorkflow.class), mock(AuditService.class), new TransactionTemplate(txm));
    }

    private <T> T record(String sql, T result) {
        statements.add(sql);
        if (txm.open == 0) statementsOutsideTx.add(sql);
        return result;
    }

    @Test
    void uploadInsertsTheInboxRowInsideOneTransactionWithTheTenantSet() {
        UUID id = controller.insertInboxRecord(TENANT, "synthetic.pdf", "key-1", 10, "hash", "application/pdf", "web_upload");
        assertNotNull(id);
        assertTrue(statements.get(0).contains("set_config"), statements.toString());
        assertTrue(statements.get(1).contains("INSERT INTO documents_inbox"), statements.toString());
        assertEquals(List.of(), statementsOutsideTx);
    }

    @Test
    void ocrResultWritesRunInsideATransactionWithTheTenantSet() {
        UUID inbox = UUID.randomUUID();
        controller.saveOcrCompleted(TENANT, inbox, "synthetic text", "stub");
        controller.saveOcrFailed(TENANT, inbox, "synthetic failure");
        controller.updateOcrStatus(TENANT, inbox, "pending", null);
        assertEquals(6, statements.size(), statements.toString());
        assertEquals(List.of(), statementsOutsideTx);
    }
}
