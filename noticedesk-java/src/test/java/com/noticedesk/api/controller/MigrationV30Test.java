package com.noticedesk.api.controller;

import com.noticedesk.api.testsupport.MigrationSchema;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

/** V30 ports packages/db 0023 (drafts.notice_id, drafts.format_profile) and 0024's backfill. */
class MigrationV30Test {

    private static final Path MIGRATIONS = Path.of("src/main/resources/db/migration");

    @Test
    void draftsGainNoticeIdAndFormatProfile() throws Exception {
        MigrationSchema schema = MigrationSchema.load(MIGRATIONS);
        assertTrue(schema.hasColumn("drafts", "notice_id"));
        assertTrue(schema.hasColumn("drafts", "format_profile"));
        assertFalse(schema.tables().get("drafts").required().contains("format_profile"));
    }

    @Test
    void migrationIsIdempotentAndCarriesTheSameCheckAndIndex() throws Exception {
        String sql = Files.readString(MIGRATIONS.resolve("V30__drafts_notice_link_format.sql"))
                .toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        assertTrue(sql.contains("add column if not exists notice_id uuid references notices (notice_id) on delete set null"));
        assertTrue(sql.contains("add column if not exists format_profile text"));
        assertTrue(sql.contains("drop constraint if exists drafts_format_profile_check"));
        assertTrue(sql.contains(
                "format_profile in ('full_submission', 'tabular_reconciliation', 'adjournment')"));
        assertTrue(sql.contains("create index if not exists idx_drafts_notice on drafts (notice_id)"));
        assertTrue(sql.contains("set routing_status = 'rejected'"));
    }

    @Test
    void nextFreeVersionAfterV29() throws Exception {
        try (var files = Files.list(MIGRATIONS)) {
            assertEquals(1, files.filter(p -> p.getFileName().toString().startsWith("V30__")).count());
        }
    }
}
