package com.noticedesk.api.service.llm;

import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.testsupport.MigrationSchema;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * The api_usage_logs insert names only columns the migrations create (it named tenant_id, which no migration created,
 * so every row failed and no cost was recorded), and each row of a draft run carries its tenant and draft id.
 */
class ApiUsageLogSchemaTest {

    private static final Path MIGRATIONS = Path.of("src/main/resources/db/migration");

    @Test
    void usageInsertMatchesTheMigratedSchema() throws Exception {
        MigrationSchema schema = MigrationSchema.load(MIGRATIONS);
        assertTrue(schema.hasColumn("api_usage_logs", "tenant_id"));
        assertTrue(schema.hasColumn("api_usage_logs", "draft_id"));
        assertEquals(List.of(), schema.check(ApiUsageLogService.USAGE_INSERT_SQL));
        assertTrue(schema.hasColumn("drafts", "failure_reason"));
        assertTrue(schema.hasColumn("drafts", "cost_inr"));
    }

    @Test
    void v31AllowsTheRunStatesAndIsIdempotent() throws Exception {
        String sql = Files.readString(MIGRATIONS.resolve("V31__draft_run_state_and_usage_tenant.sql"))
                .toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        assertTrue(sql.contains("drop constraint if exists drafts_status_check"));
        assertTrue(sql.contains("status in ('generating', 'failed', 'draft', 'partner_review', 'client_review', 'final', 'filed')"));
        assertTrue(sql.contains("add column if not exists tenant_id uuid"));
        try (var files = Files.list(MIGRATIONS)) {
            assertEquals(1, files.filter(p -> p.getFileName().toString().startsWith("V31__")).count());
        }
    }

    @Test
    void rowsOfADraftRunCarryTenantAndDraft() {
        AppProperties props = new AppProperties();
        AppProperties.Pricing.ModelPrice price = new AppProperties.Pricing.ModelPrice();
        price.setInputPerMillion(1.0);
        price.setOutputPerMillion(2.0);
        props.getPricing().getModels().put("m", price);
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        ApiUsageLogService usage = new ApiUsageLogService(jdbc, props);
        UUID tenant = UUID.randomUUID();
        UUID draft = UUID.randomUUID();
        UUID notice = UUID.randomUUID();

        // writers log with no tenant: the run's tenant fills it
        try (DraftRunContext ignored = DraftRunContext.open(tenant, draft)) {
            usage.logUsage("anthropic", "m", 1000, 100, "new_issue", null, notice);
        }
        usage.logUsage("anthropic", "m", 1000, 100, "general", null, null);

        ArgumentCaptor<MapSqlParameterSource> params = ArgumentCaptor.forClass(MapSqlParameterSource.class);
        verify(jdbc, times(2)).update(anyString(), params.capture());
        MapSqlParameterSource inRun = params.getAllValues().get(0);
        assertEquals(tenant.toString(), inRun.getValue("tenantId"));
        assertEquals(draft.toString(), inRun.getValue("draftId"));
        assertEquals(notice.toString(), inRun.getValue("noticeId"));
        assertTrue(((BigDecimal) inRun.getValue("costInr")).signum() > 0);
        MapSqlParameterSource outside = params.getAllValues().get(1);
        assertNull(outside.getValue("draftId"));
        assertNull(outside.getValue("tenantId"));
        assertNull(DraftRunContext.current());
    }
}
