package granite;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/** Dependency-free test runner: java -cp out granite.GraniteTests */
public final class GraniteTests {
    private static int checks = 0, failures = 0;

    private static void check(boolean cond, String what) {
        checks++;
        if (!cond) {
            failures++;
            System.out.println("    FAIL: " + what);
        }
    }

    private static void eq(Object got, Object want, String what) {
        check(java.util.Objects.equals(got, want), what + " -> got [" + got + "] want [" + want + "]");
    }

    private static void fails(Database db, String sql, String fragment) {
        try {
            db.execute(sql);
            check(false, "expected error containing '" + fragment + "' for: " + sql);
        } catch (SqlException e) {
            check(e.getMessage().contains(fragment), "error '" + e.getMessage() + "' should contain '" + fragment + "'");
        }
    }

    /** Render a whole result as "a,b|c,d" for compact assertions. */
    private static String rows(Result r) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < r.rows.size(); i++) {
            List<String> cells = new ArrayList<>();
            for (int c = 0; c < r.columns.size(); c++) cells.add(r.cell(i, c));
            out.add(String.join(",", cells));
        }
        return String.join("|", out);
    }

    private static Database people() {
        Database db = new Database();
        db.execute("""
                CREATE TABLE people (id INT PRIMARY KEY, name TEXT NOT NULL, age INT, city TEXT);
                INSERT INTO people VALUES (1,'Ada',36,'London'), (2,'Linus',28,'Helsinki'),
                  (3,'Grace',45,'New York'), (4,'Alan',41,'London'), (5,'Margaret',NULL,'Boston');
                """);
        return db;
    }

    // ------------------------------------------------------------------ tests
    static void lexerAndParser() {
        eq(Parser.parse("select * from t where a = 'it''s'").getClass().getSimpleName(), "Select", "parses SELECT");
        List<Lexer.Token> toks = Lexer.tokenize("SELECT a != 1.5e2 -- comment\n FROM \"Mixed Case\"");
        eq(toks.get(2).text(), "<>", "!= normalised to <>");
        eq(toks.get(3).type(), Lexer.Type.REAL, "scientific notation is REAL");
        eq(toks.get(5).text(), "Mixed Case", "quoted identifier");
        fails(new Database(), "SELEC 1", "syntax error");
        fails(new Database(), "SELECT 'open", "unterminated string");
        fails(new Database(), "SELECT 1 +", "expected an expression");
        eq(Main.splitStatements("SELECT 'a;b'; SELECT 2; -- x;y\n").size(), 2, "split respects strings and comments");
    }

    static void expressionsAndPrecedence() {
        Database db = new Database();
        eq(rows(db.query("SELECT 1 + 2 * 3, (1 + 2) * 3, 7 / 2, 7.0 / 2, 7 % 3, -2 * 3")), "7,9,3,3.5,1,-6", "arithmetic");
        eq(rows(db.query("SELECT 'a' || 'b' || 1, UPPER('x'), LENGTH('hello'), SUBSTR('granite', 1, 4)")),
                "ab1,X,5,gran", "text functions");
        eq(rows(db.query("SELECT ROUND(2.345, 2), ABS(-4), COALESCE(NULL, NULL, 3), TYPEOF(1.5)")), "2.35,4,3,REAL", "scalars");
        eq(rows(db.query("SELECT 1 BETWEEN 0 AND 2, 'B' IN ('a','B'), 'Hello' LIKE 'h%o', 5 NOT IN (1,2)")),
                "TRUE,TRUE,TRUE,TRUE", "predicates");
        fails(db, "SELECT 1 / 0", "division by zero");
        fails(db, "SELECT 9223372036854775807 + 1", "integer overflow");
        fails(db, "SELECT 'a' + 1", "needs numbers");
        fails(db, "SELECT 1 = 'a'", "cannot compare");
        fails(db, "SELECT NOPE(1)", "no such function");
    }

    static void threeValuedLogic() {
        Database db = new Database();
        eq(rows(db.query("SELECT NULL = NULL, NULL AND FALSE, NULL OR TRUE, NULL AND TRUE, NOT NULL")),
                "NULL,FALSE,TRUE,NULL,NULL", "NULL logic tables");
        eq(rows(db.query("SELECT 1 IN (2, NULL), NULL IS NULL, 3 IS NOT NULL")), "NULL,TRUE,TRUE", "IN with NULL");
        Database p = people();
        eq(rows(p.query("SELECT name FROM people WHERE age > 30 ORDER BY id")), "Ada|Grace|Alan",
                "WHERE drops rows whose condition is NULL");
        eq(rows(p.query("SELECT name FROM people WHERE NOT (age > 30)")), "Linus", "NOT NULL is still NULL");
    }

    static void selectFeatures() {
        Database db = people();
        eq(rows(db.query("SELECT name FROM people ORDER BY age DESC LIMIT 2")), "Grace|Alan", "ORDER BY DESC + LIMIT");
        eq(rows(db.query("SELECT name FROM people ORDER BY age LIMIT 2")), "Margaret|Linus", "NULLs sort first ascending");
        eq(rows(db.query("SELECT name FROM people ORDER BY id LIMIT 2 OFFSET 3")), "Alan|Margaret", "OFFSET");
        eq(rows(db.query("SELECT DISTINCT city FROM people ORDER BY city")), "Boston|Helsinki|London|New York", "DISTINCT");
        eq(rows(db.query("SELECT name, age * 2 AS double_age FROM people WHERE id = 2")), "Linus,56", "alias");
        eq(rows(db.query("SELECT name FROM people ORDER BY 1 LIMIT 1")), "Ada", "ORDER BY position");
        eq(rows(db.query("SELECT name, age AS a FROM people WHERE age IS NOT NULL ORDER BY a DESC LIMIT 1")), "Grace,45",
                "ORDER BY alias");
        eq(rows(db.query("SELECT name FROM people WHERE name LIKE 'a%' ORDER BY name")), "Ada|Alan", "LIKE is case-insensitive");
        eq(db.query("SELECT * FROM people").columns, List.of("id", "name", "age", "city"), "* expands columns");
        fails(db, "SELECT nope FROM people", "no such column");
        fails(db, "SELECT * FROM nope", "no such table");
    }

    static void aggregates() {
        Database db = people();
        eq(rows(db.query("SELECT COUNT(*), COUNT(age), SUM(age), MIN(age), MAX(name) FROM people")),
                "5,4,150,28,Margaret", "aggregates skip NULLs");
        eq(rows(db.query("SELECT AVG(age) FROM people")), "37.5", "AVG");
        eq(rows(db.query("SELECT city, COUNT(*) AS n FROM people GROUP BY city HAVING COUNT(*) > 1")), "London,2", "HAVING");
        eq(rows(db.query("SELECT city, COUNT(*) FROM people GROUP BY city ORDER BY COUNT(*) DESC, city LIMIT 2")),
                "London,2|Boston,1", "ORDER BY aggregate");
        eq(rows(db.query("SELECT COUNT(DISTINCT city) FROM people")), "4", "COUNT DISTINCT");
        eq(rows(db.query("SELECT COUNT(*), SUM(age) FROM people WHERE id > 100")), "0,NULL", "empty input aggregates");
        fails(db, "SELECT name FROM people WHERE COUNT(*) > 1", "only allowed");
        fails(db, "SELECT *, COUNT(*) FROM people", "cannot be combined");
    }

    static void joins() {
        Database db = people();
        db.execute("""
                CREATE TABLE pets (id INT PRIMARY KEY, owner INT, name TEXT);
                INSERT INTO pets VALUES (1, 1, 'Byte'), (2, 1, 'Nibble'), (3, 3, 'Bug');
                """);
        eq(rows(db.query("SELECT p.name, pets.name FROM people p JOIN pets ON pets.owner = p.id ORDER BY pets.id")),
                "Ada,Byte|Ada,Nibble|Grace,Bug", "inner join");
        eq(rows(db.query("SELECT p.name, COUNT(pets.id) FROM people p LEFT JOIN pets ON pets.owner = p.id "
                + "GROUP BY p.name ORDER BY COUNT(pets.id) DESC, p.name")),
                "Ada,2|Grace,1|Alan,0|Linus,0|Margaret,0", "left join keeps unmatched rows");
        fails(db, "SELECT name FROM people JOIN pets ON pets.owner = people.id", "ambiguous");
        eq(rows(db.query("SELECT a.name, b.name FROM people a JOIN people b ON a.city = b.city AND a.id < b.id")),
                "Ada,Alan", "self join with aliases");
    }

    static void dmlAndConstraints() {
        Database db = people();
        eq(db.execute("UPDATE people SET age = age + 1, city = 'Paris' WHERE city = 'London'").message, "2 rows updated", "update");
        eq(rows(db.query("SELECT age FROM people WHERE name = 'Ada'")), "37", "update applied");
        eq(db.execute("DELETE FROM people WHERE age IS NULL").message, "1 row deleted", "delete");
        fails(db, "INSERT INTO people VALUES (1, 'Dup', 1, 'X')", "UNIQUE constraint failed");
        fails(db, "INSERT INTO people (id, age) VALUES (9, 1)", "NOT NULL constraint failed");
        fails(db, "INSERT INTO people VALUES (9, 'x', 'old', 'y')", "is INT");
        fails(db, "INSERT INTO people VALUES (9, 'x')", "expected 4 values");

        // statements are atomic: the good first row must be rolled back too
        fails(db, "INSERT INTO people VALUES (20, 'Good', 1, 'A'), (2, 'Bad', 1, 'B')", "UNIQUE");
        eq(rows(db.query("SELECT COUNT(*) FROM people WHERE id = 20")), "0", "failed INSERT rolled back");
        fails(db, "UPDATE people SET id = 1", "UNIQUE");
        eq(rows(db.query("SELECT id FROM people ORDER BY id")), "1|2|3|4", "failed UPDATE rolled back");
        eq(rows(db.query("SELECT name FROM people WHERE id = 2")), "Linus", "index still consistent after rollback");
        db.execute("INSERT INTO people (id, name) VALUES (30, 'Partial')");
        eq(rows(db.query("SELECT age, city FROM people WHERE id = 30")), "NULL,NULL", "omitted columns are NULL");
        eq(rows(db.query("SELECT 2.0 * 2")), "4.0", "REAL arithmetic stays REAL");
    }

    static void indexesAndPlanner() {
        Database db = people();
        String plan = rows(db.query("EXPLAIN SELECT * FROM people WHERE id = 3"));
        check(plan.startsWith("INDEX LOOKUP people USING people_pkey"), "PK lookup planned: " + plan);
        plan = rows(db.query("EXPLAIN SELECT * FROM people WHERE city = 'London'"));
        check(plan.startsWith("FULL SCAN"), "no index -> full scan: " + plan);
        db.execute("CREATE INDEX people_city ON people(city)");
        plan = rows(db.query("EXPLAIN SELECT * FROM people WHERE city = 'London' AND age > 1"));
        check(plan.startsWith("INDEX LOOKUP people USING people_city"), "secondary index used: " + plan);
        eq(rows(db.query("SELECT name FROM people WHERE city = 'London' ORDER BY name")), "Ada|Alan", "index results");
        db.execute("UPDATE people SET city = 'Oslo' WHERE id = 1");
        eq(rows(db.query("SELECT name FROM people WHERE city = 'Oslo'")), "Ada", "index follows UPDATE");
        eq(rows(db.query("SELECT COUNT(*) FROM people WHERE city = 'London'")), "1", "old index entry removed");
        db.execute("CREATE UNIQUE INDEX people_name ON people(name)");
        fails(db, "INSERT INTO people VALUES (99, 'Ada', 1, 'x')", "UNIQUE constraint failed: people.name");
        // a unique index cannot be built over existing duplicates (two people live in London)
        fails(people(), "CREATE UNIQUE INDEX dup_city ON people(city)", "UNIQUE constraint failed");
    }

    /** Differential test: indexed lookups must return exactly what a full scan returns. */
    static void randomizedIndexVsScan() {
        Random rnd = new Random(42);
        Database indexed = new Database(), plain = new Database();
        String ddl = "CREATE TABLE t (id INT PRIMARY KEY, k INT, v TEXT)";
        indexed.execute(ddl);
        plain.execute(ddl);
        indexed.execute("CREATE INDEX t_k ON t(k)");
        int nextId = 1, mismatches = 0;
        for (int step = 0; step < 3000; step++) {
            int op = rnd.nextInt(10);
            String sql;
            if (op < 5) sql = "INSERT INTO t VALUES (" + nextId++ + ", " + rnd.nextInt(50) + ", 'v" + rnd.nextInt(9) + "')";
            else if (op < 7) sql = "UPDATE t SET k = " + rnd.nextInt(50) + " WHERE k = " + rnd.nextInt(50);
            else if (op < 8) sql = "DELETE FROM t WHERE k = " + rnd.nextInt(50);
            else sql = "SELECT id, v FROM t WHERE k = " + rnd.nextInt(50) + " ORDER BY id";
            String a = rows(indexed.execute(sql)), b = rows(plain.execute(sql));
            if (!a.equals(b) || !indexed.execute(sql.startsWith("SELECT") ? sql : "SELECT 1").message
                    .equals(plain.execute(sql.startsWith("SELECT") ? sql : "SELECT 1").message)) {
                mismatches++;
            }
        }
        eq(mismatches, 0, "index vs scan mismatches over 3000 random operations");
        eq(rows(indexed.query("SELECT COUNT(*), SUM(k) FROM t")), rows(plain.query("SELECT COUNT(*), SUM(k) FROM t")),
                "final tables identical");
    }

    static void persistence() throws Exception {
        Database db = people();
        db.execute("CREATE INDEX people_city ON people(city); INSERT INTO people VALUES (6, 'O''Brien', 30, NULL)");
        Path f = Files.createTempFile("granite", ".sql");
        db.save(f);
        Database back = Database.load(f);
        eq(rows(back.query("SELECT * FROM people ORDER BY id")), rows(db.query("SELECT * FROM people ORDER BY id")),
                "save/load round trip");
        check(rows(back.query("EXPLAIN SELECT * FROM people WHERE city = 'Boston'")).contains("people_city"),
                "indexes survive reload");
        eq(back.dump(), db.dump(), "dump is stable");
        Files.deleteIfExists(f);
    }

    static void ddl() {
        Database db = new Database();
        db.execute("CREATE TABLE a (x INT)");
        fails(db, "CREATE TABLE a (y INT)", "already exists");
        db.execute("CREATE TABLE IF NOT EXISTS a (y INT)");
        fails(db, "CREATE TABLE b (x INT, X TEXT)", "duplicate column");
        fails(db, "CREATE TABLE b (x INT PRIMARY KEY, y INT PRIMARY KEY)", "more than one PRIMARY KEY");
        db.execute("DROP TABLE a");
        fails(db, "DROP TABLE a", "no such table");
        db.execute("DROP TABLE IF EXISTS a");
    }

    public static void main(String[] args) throws Exception {
        record T(String name, ThrowingRunnable fn) {}
        List<T> tests = List.of(
                new T("lexer and parser", GraniteTests::lexerAndParser),
                new T("expressions and precedence", GraniteTests::expressionsAndPrecedence),
                new T("three-valued NULL logic", GraniteTests::threeValuedLogic),
                new T("SELECT: order, limit, distinct, aliases", GraniteTests::selectFeatures),
                new T("aggregates, GROUP BY, HAVING", GraniteTests::aggregates),
                new T("inner, left and self joins", GraniteTests::joins),
                new T("DML, constraints and atomic rollback", GraniteTests::dmlAndConstraints),
                new T("indexes and the query planner", GraniteTests::indexesAndPlanner),
                new T("randomized: index lookups == full scans", GraniteTests::randomizedIndexVsScan),
                new T("save / load round trip", GraniteTests::persistence),
                new T("DDL", GraniteTests::ddl));
        for (T t : tests) {
            int before = failures;
            try {
                t.fn().run();
            } catch (Throwable e) {
                failures++;
                System.out.println("    EXCEPTION: " + e);
            }
            System.out.println((failures == before ? "ok    " : "FAIL  ") + t.name());
        }
        System.out.println("\n" + checks + " checks, " + failures + " failures");
        System.exit(failures == 0 ? 0 : 1);
    }

    @FunctionalInterface
    interface ThrowingRunnable {
        void run() throws Exception;
    }
}
