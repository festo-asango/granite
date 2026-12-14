package granite;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Interactive shell and script runner.
 *
 * <pre>
 *   java -jar granite.jar                 interactive shell
 *   java -jar granite.jar demo.sql        run a script
 *   java -jar granite.jar -db shop.sql    open (and autosave) a database file
 * </pre>
 */
public final class Main {
    private static final String BANNER = """
              __ _ _ __ __ _ _ __ (_) |_ ___
             / _` | '__/ _` | '_ \\| | __/ _ \\
            | (_| | | | (_| | | | | | ||  __/
             \\__, |_|  \\__,_|_| |_|_|\\__\\___|   a small SQL database in Java
             |___/                              type .help for commands
            """;

    private Database db = new Database();
    private Path file;
    private boolean timer = true;

    public static void main(String[] args) throws IOException {
        Main m = new Main();
        int i = 0;
        if (args.length >= 2 && args[0].equals("-db")) {
            m.open(Path.of(args[1]));
            i = 2;
        }
        if (i < args.length) {
            m.timer = false;
            String script = Files.readString(Path.of(args[i]), StandardCharsets.UTF_8);
            boolean ok = m.runEchoing(script);
            m.autosave();
            System.exit(ok ? 0 : 1);
        }
        m.repl();
    }

    private void open(Path p) throws IOException {
        file = p;
        db = Files.exists(p) ? Database.load(p) : new Database();
        System.out.println("opened " + p + " (" + db.tableNames().size() + " tables)");
    }

    private void autosave() throws IOException {
        if (file != null) db.save(file);
    }

    /** Run a script, echoing each statement and its result. Like sqlite3, errors don't stop it. */
    private boolean runEchoing(String script) {
        boolean ok = true;
        for (String stmt : splitStatements(script)) {
            System.out.println("granite> " + stmt.strip().replaceAll("\\s*\\n\\s*", " ") + ";");
            ok &= runOne(stmt);
            System.out.println();
        }
        return ok;
    }

    private boolean runOne(String sql) {
        long t0 = System.nanoTime();
        try {
            Result r = db.query(sql);
            System.out.println(r.format() + (timer ? String.format(" (%.2f ms)", (System.nanoTime() - t0) / 1e6) : ""));
            return true;
        } catch (SqlException e) {
            System.out.println("error: " + e.getMessage());
            return false;
        }
    }

    /** Split on ';' outside string literals and comments. */
    static java.util.List<String> splitStatements(String script) {
        java.util.List<String> out = new java.util.ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inString = false;
        for (int i = 0; i < script.length(); i++) {
            char c = script.charAt(i);
            if (!inString && c == '-' && i + 1 < script.length() && script.charAt(i + 1) == '-') {
                while (i < script.length() && script.charAt(i) != '\n') i++;
                continue;
            }
            if (c == '\'') inString = !inString;
            if (c == ';' && !inString) {
                if (!cur.toString().isBlank()) out.add(cur.toString().strip());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        if (!cur.toString().isBlank()) out.add(cur.toString().strip());
        return out;
    }

    private void repl() throws IOException {
        System.out.print(BANNER);
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        StringBuilder buf = new StringBuilder();
        while (true) {
            System.out.print(buf.isEmpty() ? "granite> " : "    ...> ");
            System.out.flush();
            String line = in.readLine();
            if (line == null) break;
            if (buf.isEmpty() && line.strip().startsWith(".")) {
                if (!meta(line.strip())) break;
                continue;
            }
            buf.append(line).append('\n');
            if (line.strip().endsWith(";")) {
                for (String stmt : splitStatements(buf.toString())) runOne(stmt);
                buf.setLength(0);
                autosave();
            }
        }
        autosave();
    }

    /** Dot-commands, like the sqlite3 shell. Returns false to quit. */
    private boolean meta(String cmd) throws IOException {
        String[] parts = cmd.split("\\s+", 2);
        switch (parts[0]) {
            case ".quit", ".exit" -> { return false; }
            case ".tables" -> System.out.println(db.tableNames().isEmpty() ? "(no tables)" : String.join("  ", db.tableNames()));
            case ".schema" -> {
                for (String t : parts.length > 1 ? java.util.List.of(parts[1]) : db.tableNames()) {
                    try {
                        System.out.println(db.schema(t));
                    } catch (SqlException e) {
                        System.out.println("error: " + e.getMessage());
                    }
                }
            }
            case ".save" -> {
                Path p = parts.length > 1 ? Path.of(parts[1]) : file;
                if (p == null) System.out.println("usage: .save FILE");
                else { db.save(p); file = p; System.out.println("saved to " + p); }
            }
            case ".open" -> {
                if (parts.length < 2) System.out.println("usage: .open FILE");
                else open(Path.of(parts[1]));
            }
            case ".read" -> {
                if (parts.length < 2) System.out.println("usage: .read FILE");
                else runEchoing(Files.readString(Path.of(parts[1]), StandardCharsets.UTF_8));
            }
            case ".dump" -> System.out.print(db.dump());
            case ".timer" -> { timer = parts.length < 2 || parts[1].equals("on"); System.out.println("timer " + (timer ? "on" : "off")); }
            case ".help" -> System.out.println("""
                    SQL statements end with ';'. Commands:
                      .tables              list tables
                      .schema [TABLE]      show columns, row counts, indexes
                      .open FILE           open (and autosave to) a database file
                      .save [FILE]         save the database
                      .read FILE           run a SQL script
                      .dump                print the database as SQL
                      .timer on|off        show query times
                      .quit                exit""");
            default -> System.out.println("unknown command " + parts[0] + "; try .help");
        }
        return true;
    }
}
