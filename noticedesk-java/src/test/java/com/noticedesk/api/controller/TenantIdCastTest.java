package com.noticedesk.api.controller;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The session's tenant id is a String; bound as {@code :tid} against a uuid column without a cast, Postgres answers
 * "column tenant_id is of type uuid but expression is of type character varying" (an INSERT) or "operator does not
 * exist: uuid = character varying" (a WHERE), and the route answers 500. Found on a real Postgres for
 * POST /v1/clients/{id}/registrations; the same mistake sat in the triage insert, the e-mail intake insert and the
 * identity lookups of inbox routing. Every {@code :tid} in the SQL of the application must be cast, or be the value
 * of {@code set_config}, or come from a class that binds a {@link java.util.UUID} (listed below).
 */
class TenantIdCastTest {

    private static final Path MAIN = Path.of("src/main/java/com/noticedesk/api");
    private static final Pattern TID = Pattern.compile(":tid\\b");
    /** Classes whose {@code :tid} parameter is bound as a UUID object (no cast needed). */
    private static final Set<String> BINDS_UUID = Set.of("JdbcPromotionStore.java");

    @Test
    void everyTenantIdParameterIsCastToUuid() throws Exception {
        List<String> problems = new ArrayList<>();
        try (Stream<Path> files = Files.walk(MAIN)) {
            for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                if (BINDS_UUID.contains(f.getFileName().toString())) continue;
                problems.addAll(uncast(f.getFileName().toString(), Files.readString(f)));
            }
        }
        assertEquals(List.of(), problems);
    }

    @Test
    void theCheckSeesAnUncastTenantId() {
        assertEquals(1, uncast("X.java", "VALUES (:tid, :cid, :rtype)").size());
        assertEquals(1, uncast("X.java", "WHERE tenant_id = :tid AND pan = :pan").size());
        assertTrue(uncast("X.java", "VALUES (CAST(:tid AS uuid), :cid) WHERE tenant_id = :tid::uuid").isEmpty());
        assertTrue(uncast("X.java", "SELECT set_config('app.current_tenant', :tid, true)").isEmpty());
    }

    static List<String> uncast(String file, String source) {
        List<String> out = new ArrayList<>();
        Matcher m = TID.matcher(source);
        while (m.find()) {
            String before = source.substring(Math.max(0, m.start() - 40), m.start());
            String after = source.substring(m.end(), Math.min(source.length(), m.end() + 12));
            boolean cast = before.matches("(?s).*CAST\\(\\s*$") && after.matches("(?is)\\s*AS\\s+uuid.*");
            boolean colonCast = after.startsWith("::uuid");
            boolean setConfig = before.matches("(?s).*set_config\\('app\\.current_tenant',\\s*$");
            if (!cast && !colonCast && !setConfig) {
                int line = source.substring(0, m.start()).split("\n", -1).length;
                out.add(file + ":" + line);
            }
        }
        return out;
    }
}
