package com.noticedesk.api.matching;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.noticedesk.api.service.ocr.LocalOcrProvider;
import com.noticedesk.api.service.privacy.NoticeAnonymiser;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Local, free converter from a notice PDF plus its answer key to the notice JSON the matching eval runner reads
 * ({@code notice_id}, {@code document_type}, {@code full_ocr_text}, {@code answer_key}). No model call: the text is read
 * with {@link LocalOcrProvider} (the PDF text layer through PDFBox; a scanned page through the local {@code tesseract}
 * command when installed, else refused) and, by default, anonymised with {@link NoticeAnonymiser} as the PDF pipeline does
 * before any model sees a notice ({@code NOTICE_ANONYMISE=off} keeps the text as read; the mapping is not saved).
 *
 * <p>Opt-in tool, run on a laptop:
 * <pre>
 * NOTICE_CONVERT=true PRIVATE_SEED_DIR=~/noticedesk-private mvn -q test -Dtest=SyntheticNoticeConverter
 * </pre>
 * Reads every {@code $PRIVATE_SEED_DIR/synthetic/<name>.pdf} with its answer key {@code <name>.md} (the Markdown shape in
 * {@link #parseMarkdownKey}) or {@code <name>.answer.json} (the {@code answer_key} object itself), and writes
 * {@code $PRIVATE_SEED_DIR/notices/<name>.json}. An existing notice file is kept unless {@code NOTICE_CONVERT_OVERWRITE=true}.
 * Refused when {@code PRIVATE_SEED_DIR} is unset or inside a git working tree. Prints file names and counts only.
 */
class SyntheticNoticeConverter {

    static final String INPUT_DIR = "synthetic";
    static final String OUTPUT_DIR = "notices";

    @Test
    void convertSyntheticNotices() throws IOException {
        Function<String, String> env = name -> {
            String v = System.getenv(name);
            return v != null && !v.isBlank() ? v : System.getProperty(name);
        };
        Assumptions.assumeTrue("true".equalsIgnoreCase(env.apply("NOTICE_CONVERT")), "NOTICE_CONVERT not set to true");
        String dir = env.apply("PRIVATE_SEED_DIR");
        Assumptions.assumeTrue(dir != null && !dir.isBlank(), "PRIVATE_SEED_DIR not set");
        boolean anonymise = !"off".equalsIgnoreCase(String.valueOf(env.apply("NOTICE_ANONYMISE")).trim());
        boolean overwrite = "true".equalsIgnoreCase(env.apply("NOTICE_CONVERT_OVERWRITE"));
        int written = convertAll(new File(dir), anonymise, overwrite, System.out);
        System.out.println("Notice JSON written: " + written);
    }

    // ------------------------------------------------------------------ folder run

    /** Converts every PDF of {@code <seed>/synthetic} that has an answer key; returns the number of notice files written. */
    static int convertAll(File seedDir, boolean anonymise, boolean overwrite, PrintStream out) throws IOException {
        if (insideGitWorkTree(seedDir)) {
            throw new IllegalStateException("REFUSED: PRIVATE_SEED_DIR is inside a git working tree; keep private data outside the repository");
        }
        File in = new File(seedDir, INPUT_DIR);
        File outDir = new File(seedDir, OUTPUT_DIR);
        File[] pdfs = in.listFiles((d, n) -> n.toLowerCase(Locale.ROOT).endsWith(".pdf"));
        if (pdfs == null || pdfs.length == 0) {
            out.println("No PDF in " + in.getAbsolutePath());
            return 0;
        }
        Arrays.sort(pdfs);
        if (!outDir.isDirectory() && !outDir.mkdirs()) throw new IOException("cannot create " + outDir.getAbsolutePath());
        ObjectMapper om = new ObjectMapper();
        LocalOcrProvider ocr = new LocalOcrProvider();
        int written = 0;
        for (File pdf : pdfs) {
            String base = pdf.getName().substring(0, pdf.getName().length() - 4);
            File target = new File(outDir, base + ".json");
            if (target.exists() && !overwrite) {
                out.println(base + ": skipped (" + target.getName() + " exists; NOTICE_CONVERT_OVERWRITE=true replaces it)");
                continue;
            }
            KeyInput key = readKey(in, base, om);
            if (key == null) {
                out.println(base + ": skipped (no " + base + ".md or " + base + ".answer.json)");
                continue;
            }
            String text = ocr.process(Files.readAllBytes(pdf.toPath()), pdf.getName(), "application/pdf").text();
            if (anonymise) text = NoticeAnonymiser.anonymise(text).text();
            ObjectNode notice = noticeJson(om, key.noticeId() != null ? key.noticeId() : base, key.documentType(), text, key.answerKey());
            om.writerWithDefaultPrettyPrinter().writeValue(target, notice);
            written++;
            out.println(base + ": " + target.getName() + " written | document_type=" + notice.path("document_type").asText()
                    + " | issues=" + key.answerKey().path("issues").size() + " | text chars=" + text.length()
                    + " | anonymised=" + anonymise);
        }
        return written;
    }

    /** The answer key of one notice: from {@code <base>.answer.json} when present, else {@code <base>.md}; null when neither. */
    static KeyInput readKey(File dir, String base, ObjectMapper om) throws IOException {
        File json = new File(dir, base + ".answer.json");
        if (json.isFile()) {
            JsonNode k = om.readTree(json);
            ObjectNode key = k.has("answer_key") ? (ObjectNode) k.get("answer_key") : (ObjectNode) k;
            validate(key);
            return new KeyInput(textOrNull(k.path("notice_id")), textOrNull(k.path("document_type")), key);
        }
        File md = new File(dir, base + ".md");
        if (md.isFile()) return parseMarkdownKey(Files.readString(md.toPath(), StandardCharsets.UTF_8), om);
        return null;
    }

    private static String textOrNull(JsonNode n) {
        return n.isTextual() && !n.asText().isBlank() ? n.asText().trim() : null;
    }

    static boolean insideGitWorkTree(File dir) {
        File d = dir.getAbsoluteFile();
        while (d != null) {
            if (new File(d, ".git").exists()) return true;
            d = d.getParentFile();
        }
        return false;
    }

    // ------------------------------------------------------------------ notice JSON

    /**
     * The runner's notice JSON. {@code documentType} null: {@code scn_74} when the text names Section 74 in its opening part,
     * else {@code scn_73} (the triage model normally decides this; the converter makes no call).
     */
    static ObjectNode noticeJson(ObjectMapper om, String noticeId, String documentType, String text, ObjectNode answerKey) {
        ObjectNode n = om.createObjectNode();
        n.put("notice_id", noticeId);
        n.put("document_type", documentType != null ? documentType : guessDocumentType(text));
        n.put("full_ocr_text", text);
        n.set("answer_key", answerKey);
        return n;
    }

    private static final Pattern SECTION_74 = Pattern.compile("(?i)section\\s*74(?![0-9(]*A)\\b");

    static String guessDocumentType(String text) {
        String head = text == null ? "" : text.substring(0, Math.min(text.length(), 3000));
        return SECTION_74.matcher(head).find() ? "scn_74" : "scn_73";
    }

    // ------------------------------------------------------------------ Markdown answer key

    /** A parsed answer key with the optional notice id and document type it names. */
    record KeyInput(String noticeId, String documentType, ObjectNode answerKey) {}

    private static final Pattern META = Pattern.compile("(?i)^\\s*[-*]?\\s*(notice_id|document_type|expected_objections|expected_issues|para_count)\\s*:\\s*(.+?)\\s*$");

    /**
     * Reads a Markdown answer key: optional {@code key: value} lines ({@code notice_id}, {@code document_type},
     * {@code expected_objections}, {@code para_count}) and one table with a row per expected issue. Header cells are matched
     * case-insensitively: a cell with "issue" or "#" is the issue number, "status" the status, "acceptable" or "alternative"
     * the acceptable alternative cards, another cell with "card" the expected card, "para" the notice paragraphs, "kind"
     * the kind; other columns (notes) are ignored. Status is full, partial or none ("no card" / "no match" read as none).
     * A card cell of "", "-", "—" or "none" is no card; several cards are separated by commas, "/" or " or ". An issue
     * with no card has status none; full and partial need a card. The expected card comes first in {@code card_ids}, the
     * acceptable alternatives after it: the runner counts any of them as the right primary card.
     *
     * @throws IllegalArgumentException naming the line, for a table that cannot be read
     */
    static KeyInput parseMarkdownKey(String md, ObjectMapper om) {
        Map<String, String> meta = new LinkedHashMap<>();
        List<String[]> table = new ArrayList<>();
        List<Integer> tableLines = new ArrayList<>();
        String[] lines = md.split("\\R");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.startsWith("|")) {
                String[] cells = splitRow(line);
                if (Arrays.stream(cells).allMatch(c -> c.matches(":?-{2,}:?"))) continue;   // the separator row
                table.add(cells);
                tableLines.add(i + 1);
                continue;
            }
            Matcher m = META.matcher(line);
            if (m.matches()) meta.put(m.group(1).toLowerCase(Locale.ROOT), m.group(2).replace("`", "").trim());
        }
        if (table.size() < 2) throw new IllegalArgumentException("answer key: no table with a header row and at least one issue row");

        String[] header = table.get(0);
        int cIssue = -1, cStatus = -1, cCard = -1, cAlt = -1, cParas = -1, cKind = -1;
        for (int c = 0; c < header.length; c++) {
            String h = header[c].toLowerCase(Locale.ROOT);
            if (cAlt < 0 && (h.contains("acceptable") || h.contains("alternative"))) cAlt = c;
            else if (cStatus < 0 && h.contains("status")) cStatus = c;
            else if (cCard < 0 && h.contains("card")) cCard = c;
            else if (cParas < 0 && h.contains("para")) cParas = c;
            else if (cKind < 0 && h.contains("kind")) cKind = c;
            else if (cIssue < 0 && (h.contains("issue") || h.equals("#") || h.equals("no") || h.equals("no."))) cIssue = c;
        }
        if (cStatus < 0 || cCard < 0) {
            throw new IllegalArgumentException("answer key line " + tableLines.get(0) + ": the table needs a Status and a Card column");
        }

        ObjectNode key = om.createObjectNode();
        ArrayNode issues = om.createArrayNode();
        for (int r = 1; r < table.size(); r++) {
            String[] row = table.get(r);
            int lineNo = tableLines.get(r);
            String status = normaliseStatus(cell(row, cStatus));
            if (status == null) {
                throw new IllegalArgumentException("answer key line " + lineNo + ": status '" + cell(row, cStatus) + "' is not full, partial or none");
            }
            List<String> cards = cardList(cell(row, cCard));
            List<String> alternates = cAlt >= 0 ? cardList(cell(row, cAlt)) : List.of();
            if ("none".equals(status) && !(cards.isEmpty() && alternates.isEmpty())) {
                throw new IllegalArgumentException("answer key line " + lineNo + ": status none takes no card");
            }
            if (!"none".equals(status) && cards.isEmpty()) {
                throw new IllegalArgumentException("answer key line " + lineNo + ": status " + status + " needs the expected card");
            }
            ObjectNode issue = issues.addObject();
            String no = cIssue >= 0 ? cell(row, cIssue).replaceAll("\\D", "") : "";
            issue.put("issue_no", no.isEmpty() ? r : Integer.parseInt(no));
            issue.put("status", status);
            ArrayNode ids = issue.putArray("card_ids");
            for (String c : cards) ids.add(c);
            for (String c : alternates) if (!cards.contains(c)) ids.add(c);
            if (cKind >= 0 && !cell(row, cKind).isBlank()) issue.put("kind", cell(row, cKind).toLowerCase(Locale.ROOT));
            if (cParas >= 0 && !cell(row, cParas).isBlank()) {
                ArrayNode paras = issue.putArray("notice_paras");
                for (String p : cell(row, cParas).split("[,;]|\\s+and\\s+")) if (!p.isBlank()) paras.add(p.trim());
            }
        }
        key.put("expected_issues", meta.containsKey("expected_issues") ? intMeta(meta, "expected_issues") : issues.size());
        if (meta.containsKey("expected_objections")) key.put("expected_objections", intMeta(meta, "expected_objections"));
        key.set("issues", issues);
        if (meta.containsKey("para_count")) key.put("para_count", intMeta(meta, "para_count"));
        validate(key);
        return new KeyInput(meta.get("notice_id"), meta.get("document_type"), key);
    }

    private static int intMeta(Map<String, String> meta, String name) {
        try {
            return Integer.parseInt(meta.get(name).trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("answer key: " + name + " must be a whole number (got '" + meta.get(name) + "')");
        }
    }

    private static String[] splitRow(String line) {
        String inner = line.trim();
        if (inner.startsWith("|")) inner = inner.substring(1);
        if (inner.endsWith("|")) inner = inner.substring(0, inner.length() - 1);
        String[] cells = inner.split("\\|", -1);
        for (int i = 0; i < cells.length; i++) cells[i] = cells[i].replace("`", "").replace("**", "").trim();
        return cells;
    }

    private static String cell(String[] row, int c) {
        return c >= 0 && c < row.length ? row[c] : "";
    }

    static String normaliseStatus(String raw) {
        String s = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        return switch (s) {
            case "full", "full match" -> "full";
            case "partial", "partial match" -> "partial";
            case "none", "no card", "no match", "no entry" -> "none";
            default -> null;
        };
    }

    static List<String> cardList(String cell) {
        List<String> out = new ArrayList<>();
        String c = cell == null ? "" : cell.trim();
        if (c.isEmpty() || c.equals("-") || c.equals("—") || c.equals("–") || c.equalsIgnoreCase("none") || c.equalsIgnoreCase("n/a")) {
            return out;
        }
        for (String part : c.split(",|/|\\s+or\\s+")) {
            String id = part.trim().toUpperCase(Locale.ROOT);
            if (!id.isEmpty() && !out.contains(id)) out.add(id);
        }
        return out;
    }

    /** Checks the shape the runner reads: every issue has a known status, a card unless status none, none card for none. */
    static void validate(ObjectNode key) {
        JsonNode issues = key.path("issues");
        if (!issues.isArray() || issues.isEmpty()) throw new IllegalArgumentException("answer key: 'issues' must be a non-empty array");
        for (JsonNode i : issues) {
            String status = normaliseStatus(i.path("status").asText(""));
            if (status == null) throw new IllegalArgumentException("answer key issue " + i.path("issue_no").asText("?") + ": unknown status");
            boolean hasCard = i.path("card_ids").isArray() && !i.path("card_ids").isEmpty();
            if ("none".equals(status) == hasCard) {
                throw new IllegalArgumentException("answer key issue " + i.path("issue_no").asText("?")
                        + ("none".equals(status) ? ": status none takes no card" : ": status " + status + " needs card_ids"));
            }
        }
    }
}
