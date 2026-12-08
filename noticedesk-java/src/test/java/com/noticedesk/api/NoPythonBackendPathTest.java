package com.noticedesk.api;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Python backend ({@code apps/api}) was removed. No Java source, test or resource may read a file from
 * there any more: a string literal holding that path would silently find nothing at runtime. Comments that
 * mention the old location for history are allowed; only quoted paths are refused.
 */
class NoPythonBackendPathTest {

    // Built from parts so this file does not match its own pattern.
    private static final Pattern QUOTED_PATH =
            Pattern.compile("\"[^\"\\n]*" + Pattern.quote("apps" + "/" + "api") + "[^\"\\n]*\"");

    @Test
    void noSourceReadsAFileUnderTheRemovedPythonBackend() throws IOException {
        Path src = Paths.get("src");
        assertTrue(Files.isDirectory(src), "run from noticedesk-java");
        List<String> offenders;
        try (Stream<Path> files = Files.walk(src)) {
            offenders = files
                    .filter(Files::isRegularFile)
                    .filter(p -> {
                        String n = p.getFileName().toString();
                        return n.endsWith(".java") || n.endsWith(".yml") || n.endsWith(".yaml")
                                || n.endsWith(".properties");
                    })
                    .filter(p -> {
                        try {
                            return QUOTED_PATH.matcher(Files.readString(p, StandardCharsets.UTF_8)).find();
                        } catch (IOException e) {
                            throw new RuntimeException(e);
                        }
                    })
                    .map(Path::toString)
                    .toList();
        }
        assertEquals(List.of(), offenders);
    }
}
