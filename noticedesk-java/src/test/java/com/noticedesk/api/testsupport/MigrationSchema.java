package com.noticedesk.api.testsupport;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The table / column schema the Flyway migrations build, read from the migration files without a
 * database, and a checker for the SQL a controller sends.
 *
 * <p>The test suite has no Postgres rig (Flyway is off in tests), so a column the code names but no
 * migration creates only showed up at run time. This reads {@code CREATE TABLE}, {@code ALTER TABLE ...
 * ADD / DROP / RENAME / ALTER COLUMN} from every {@code V*.sql}, in version order, and checks the column
 * names in a controller's SQL against it: {@code alias.column} references, {@code INSERT} column lists
 * (including NOT NULL columns without a default), {@code UPDATE ... SET} targets, and the plain column
 * names of a single-table statement. It is a deliberately small reader, not a SQL parser: dynamic SQL
 * built at run time and statements it cannot read are skipped, never guessed.
 */
public final class MigrationSchema {

    /** A table's columns and, among them, the ones an INSERT must name (NOT NULL, no default). */
    public record Table(Set<String> columns, Set<String> required) {}

    private final Map<String, Table> tables = new LinkedHashMap<>();

    private static final Set<String> NOT_COLUMN_STARTS =
            Set.of("constraint", "primary", "unique", "foreign", "check", "exclude", "like");
    private static final Set<String> SQL_WORDS = Set.of(
            "select", "from", "where", "and", "or", "not", "null", "is", "in", "as", "on", "join", "left", "right",
            "inner", "outer", "cross", "lateral", "order", "by", "group", "limit", "offset", "desc", "asc", "set",
            "values", "returning", "into", "update", "insert", "delete", "case", "when", "then", "else", "end",
            "true", "false", "distinct", "having", "using", "with", "any", "all", "exists", "between", "like",
            "ilike", "coalesce", "now", "count", "max", "min", "length", "cast", "uuid", "jsonb", "text",
            "int", "integer", "interval", "current_date", "current_timestamp", "for", "nulls", "first", "last",
            "conflict", "do", "nothing", "excluded", "default", "lower", "upper", "trim", "sum", "avg", "string_agg",
            "array_agg", "jsonb_build_object", "to_char", "date", "timestamptz", "boolean", "bigint", "numeric");

    public static MigrationSchema load(Path migrationDir) throws IOException {
        MigrationSchema schema = new MigrationSchema();
        List<Path> files;
        try (Stream<Path> s = Files.list(migrationDir)) {
            files = s.filter(p -> p.getFileName().toString().matches("V\\d+__.*\\.sql"))
                    .sorted(Comparator.comparingInt(MigrationSchema::version))
                    .toList();
        }
        for (Path f : files) {
            schema.apply(Files.readString(f));
        }
        return schema;
    }

    private static int version(Path p) {
        String name = p.getFileName().toString();
        return Integer.parseInt(name.substring(1, name.indexOf("__")));
    }

    public Map<String, Table> tables() {
        return tables;
    }

    public boolean hasColumn(String table, String column) {
        Table t = tables.get(table);
        return t != null && t.columns().contains(column);
    }

    // ---- migrations -------------------------------------------------------------------------

    void apply(String sql) {
        for (String stmt : splitStatements(stripComments(sql))) {
            String s = stmt.strip();
            String lower = s.toLowerCase(Locale.ROOT);
            Matcher create = Pattern.compile(
                    "^create\\s+(?:unlogged\\s+)?table\\s+(?:if\\s+not\\s+exists\\s+)?(?:public\\.)?\"?(\\w+)\"?\\s*\\(")
                    .matcher(lower);
            if (create.find()) {
                String body = s.substring(create.end(), matchingParen(s, create.end() - 1));
                Table t = tables.computeIfAbsent(create.group(1),
                        k -> new Table(new LinkedHashSet<>(), new LinkedHashSet<>()));
                for (String item : splitTopLevel(body, ',')) {
                    addColumnDefinition(t, item.strip());
                }
                continue;
            }
            Matcher alter = Pattern.compile(
                    "^alter\\s+table\\s+(?:if\\s+exists\\s+)?(?:only\\s+)?(?:public\\.)?\"?(\\w+)\"?\\s+")
                    .matcher(lower);
            if (alter.find()) {
                Table t = tables.get(alter.group(1));
                if (t == null) continue;
                for (String action : splitTopLevel(s.substring(alter.end()), ',')) {
                    applyAlterAction(t, action.strip());
                }
            }
        }
    }

    private static void addColumnDefinition(Table t, String def) {
        String[] words = def.split("\\s+", 2);
        if (words.length == 0 || words[0].isEmpty()) return;
        String name = unquote(words[0]);
        if (NOT_COLUMN_STARTS.contains(name)) return;
        t.columns().add(name);
        String rest = words.length > 1 ? words[1].toLowerCase(Locale.ROOT) : "";
        boolean notNull = rest.contains("not null") || rest.contains("primary key");
        boolean hasDefault = rest.contains("default ") || rest.contains("generated ")
                || rest.startsWith("serial") || rest.startsWith("bigserial");
        if (notNull && !hasDefault && !rest.contains("primary key")) {
            t.required().add(name);
        }
    }

    private static void applyAlterAction(Table t, String action) {
        String lower = action.toLowerCase(Locale.ROOT);
        Matcher m;
        if ((m = Pattern.compile("^add\\s+column\\s+(?:if\\s+not\\s+exists\\s+)?(.*)$", Pattern.DOTALL).matcher(lower)).find()) {
            addColumnDefinition(t, action.substring(m.start(1)));
        } else if ((m = Pattern.compile("^add\\s+(?!constraint|primary|unique|foreign|check|exclude)(\\S.*)$",
                Pattern.DOTALL).matcher(lower)).find()) {
            addColumnDefinition(t, action.substring(m.start(1)));
        } else if ((m = Pattern.compile("^drop\\s+column\\s+(?:if\\s+exists\\s+)?\"?(\\w+)\"?").matcher(lower)).find()) {
            t.columns().remove(m.group(1));
            t.required().remove(m.group(1));
        } else if ((m = Pattern.compile("^rename\\s+column\\s+\"?(\\w+)\"?\\s+to\\s+\"?(\\w+)\"?").matcher(lower)).find()) {
            boolean req = t.required().remove(m.group(1));
            t.columns().remove(m.group(1));
            t.columns().add(m.group(2));
            if (req) t.required().add(m.group(2));
        } else if ((m = Pattern.compile("^alter\\s+(?:column\\s+)?\"?(\\w+)\"?\\s+(set|drop)\\s+(not\\s+null|default)").matcher(lower)).find()) {
            String col = m.group(1);
            boolean set = m.group(2).equals("set");
            if (m.group(3).startsWith("not")) {
                if (set) t.required().add(col); else t.required().remove(col);
            } else if (set) {
                t.required().remove(col);
            }
        }
    }

    // ---- controller SQL --------------------------------------------------------------------

    /** SQL statements written as text blocks or string literals (joined across {@code +}) in a Java source. */
    public static List<String> sqlInJavaSource(String source) {
        List<String> out = new ArrayList<>();
        Matcher blocks = Pattern.compile("\"\"\"\\s*\\n(.*?)\"\"\"", Pattern.DOTALL).matcher(source);
        StringBuilder rest = new StringBuilder();
        int last = 0;
        while (blocks.find()) {
            out.add(blocks.group(1));
            rest.append(source, last, blocks.start());
            last = blocks.end();
        }
        rest.append(source.substring(last));
        Matcher joined = Pattern.compile("\"((?:[^\"\\\\\\n]|\\\\.)*)\"((?:\\s*\\+\\s*\"(?:[^\"\\\\\\n]|\\\\.)*\")*)")
                .matcher(rest);
        while (joined.find()) {
            StringBuilder sb = new StringBuilder(joined.group(1));
            Matcher more = Pattern.compile("\"((?:[^\"\\\\\\n]|\\\\.)*)\"").matcher(joined.group(2));
            while (more.find()) sb.append(more.group(1));
            out.add(sb.toString());
        }
        return out.stream()
                .filter(s -> s.strip().toLowerCase(Locale.ROOT).matches("(?s)^(select|insert|update|delete)\\s.*"))
                .filter(s -> !s.contains("set_config("))
                .toList();
    }

    /** Problems in one statement: unknown tables, unknown columns, missing required INSERT columns. */
    public List<String> check(String statement) {
        List<String> problems = new ArrayList<>();
        String sql = stripComments(statement).toLowerCase(Locale.ROOT)
                .replaceAll("'(?:[^']|'')*'", "''")
                .replaceAll("::\\w+(\\[\\])?", "")
                .replaceAll("\\s+", " ")
                .strip();

        Map<String, String> aliases = new LinkedHashMap<>();
        Matcher ref = Pattern.compile("\\b(from|join|into|update)\\s+(\\w+)(?:\\s+(?:as\\s+)?(\\w+))?").matcher(sql);
        while (ref.find()) {
            String table = ref.group(2);
            if (SQL_WORDS.contains(table) || sql.charAt(Math.max(0, ref.start(2) - 1)) == '(') continue;
            if (!tables.containsKey(table)) {
                problems.add("unknown table " + table);
                continue;
            }
            aliases.put(table, table);
            String alias = ref.group(3);
            if (alias != null && !SQL_WORDS.contains(alias)) aliases.put(alias, table);
        }

        Matcher qualified = Pattern.compile("(?<![\\w:.])(\\w+)\\.(\\w+)\\b").matcher(sql);
        while (qualified.find()) {
            String table = aliases.get(qualified.group(1));
            if (table != null && !hasColumn(table, qualified.group(2))) {
                problems.add("unknown column " + table + "." + qualified.group(2)
                        + " (as " + qualified.group(1) + "." + qualified.group(2) + ")");
            }
        }

        Matcher insert = Pattern.compile("^insert into (\\w+) ?\\(([^)]*)\\)").matcher(sql);
        if (insert.find() && tables.containsKey(insert.group(1))) {
            String table = insert.group(1);
            Set<String> named = new LinkedHashSet<>();
            for (String c : insert.group(2).split(",")) {
                String col = c.strip();
                named.add(col);
                if (!hasColumn(table, col)) problems.add("unknown column " + table + "." + col + " (INSERT)");
            }
            for (String req : tables.get(table).required()) {
                if (!named.contains(req)) problems.add("INSERT into " + table + " misses NOT NULL column " + req);
            }
        }

        Matcher update = Pattern.compile("^update (\\w+) set (.*?)(?: where | returning |$)").matcher(sql);
        if (update.find() && tables.containsKey(update.group(1))) {
            for (String assignment : splitTopLevel(update.group(2), ',')) {
                String col = assignment.split("=", 2)[0].strip();
                if (col.matches("\\w+") && !hasColumn(update.group(1), col)) {
                    problems.add("unknown column " + update.group(1) + "." + col + " (UPDATE SET)");
                }
            }
        }

        // A statement on one table without aliases: its plain identifiers are that table's columns.
        Set<String> distinctTables = new LinkedHashSet<>(aliases.values());
        boolean aliased = aliases.keySet().stream().anyMatch(a -> !tables.containsKey(a));
        if (distinctTables.size() == 1 && !aliased) {
            String table = distinctTables.iterator().next();
            String body = sql.replaceAll("\\b(from|join|into|update) " + table + "\\b", " ")
                    .replaceAll("\\bas \\w+", " ")
                    .replaceAll(":\\w+", " ")
                    .replaceAll("\\b\\d+\\b", " ");
            Matcher ident = Pattern.compile("(?<![\\w.])([a-z_][a-z0-9_]*)(?![\\w.(])").matcher(body);
            while (ident.find()) {
                String word = ident.group(1);
                if (SQL_WORDS.contains(word)) continue;
                if (!hasColumn(table, word)) problems.add("unknown column " + table + "." + word);
            }
        }
        return problems.stream().distinct().toList();
    }

    // ---- small text helpers ----------------------------------------------------------------

    static String stripComments(String sql) {
        return sql.replaceAll("--[^\\n]*", "");
    }

    /** Splits on ';' outside quotes, dollar quotes and parentheses. */
    static List<String> splitStatements(String sql) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuote = false;
        String dollar = null;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (dollar != null) {
                if (sql.startsWith(dollar, i)) {
                    cur.append(dollar);
                    i += dollar.length() - 1;
                    dollar = null;
                } else {
                    cur.append(c);
                }
                continue;
            }
            if (!inQuote && c == '$') {
                Matcher m = Pattern.compile("^\\$\\w*\\$").matcher(sql.substring(i));
                if (m.find()) {
                    dollar = m.group();
                    cur.append(dollar);
                    i += dollar.length() - 1;
                    continue;
                }
            }
            if (c == '\'') inQuote = !inQuote;
            if (c == ';' && !inQuote) {
                out.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        if (!cur.toString().isBlank()) out.add(cur.toString());
        return out;
    }

    static List<String> splitTopLevel(String s, char sep) {
        List<String> out = new ArrayList<>();
        int depth = 0;
        boolean inQuote = false;
        StringBuilder cur = new StringBuilder();
        for (char c : s.toCharArray()) {
            if (c == '\'') inQuote = !inQuote;
            if (!inQuote) {
                if (c == '(') depth++;
                if (c == ')') depth--;
                if (c == sep && depth == 0) {
                    out.add(cur.toString());
                    cur.setLength(0);
                    continue;
                }
            }
            cur.append(c);
        }
        out.add(cur.toString());
        return out;
    }

    private static int matchingParen(String s, int open) {
        int depth = 0;
        boolean inQuote = false;
        for (int i = open; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\'') inQuote = !inQuote;
            if (inQuote) continue;
            if (c == '(') depth++;
            if (c == ')' && --depth == 0) return i;
        }
        return s.length();
    }

    private static String unquote(String name) {
        return name.replace("\"", "").toLowerCase(Locale.ROOT);
    }
}
