package granite;

/** Rough performance numbers: java -cp out:out-test granite.Bench */
public final class Bench {
    public static void main(String[] args) {
        int n = args.length > 0 ? Integer.parseInt(args[0]) : 100_000;
        Database db = new Database();
        db.execute("CREATE TABLE events (id INT PRIMARY KEY, user_id INT, kind TEXT, amount REAL)");
        db.execute("CREATE INDEX events_user ON events(user_id)");

        long t0 = System.nanoTime();
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= n; i++) {
            if (sb.isEmpty()) sb.append("INSERT INTO events VALUES ");
            else sb.append(", ");
            sb.append('(').append(i).append(", ").append(i % 1000).append(", '")
              .append(i % 3 == 0 ? "refund" : "sale").append("', ").append(i % 97).append(".5)");
            if (i % 1000 == 0) {
                db.execute(sb.toString());
                sb.setLength(0);
            }
        }
        if (!sb.isEmpty()) db.execute(sb.toString());
        report("insert", n, t0);

        warm(db);
        int lookups = 20_000;
        t0 = System.nanoTime();
        for (int i = 0; i < lookups; i++) db.query("SELECT amount FROM events WHERE id = " + (1 + (i * 7919) % n));
        report("primary-key lookup (parse + plan + execute)", lookups, t0);

        t0 = System.nanoTime();
        for (int i = 0; i < 2_000; i++) db.query("SELECT COUNT(*) FROM events WHERE user_id = " + (i % 1000));
        report("secondary-index lookup", 2_000, t0);

        t0 = System.nanoTime();
        int scans = 20;
        for (int i = 0; i < scans; i++) db.query("SELECT kind, COUNT(*), SUM(amount) FROM events GROUP BY kind");
        double perScan = (System.nanoTime() - t0) / 1e6 / scans;
        System.out.printf("full scan + GROUP BY over %,d rows: %.1f ms per query%n", n, perScan);
    }

    private static void warm(Database db) {
        for (int i = 0; i < 5_000; i++) db.query("SELECT amount FROM events WHERE id = " + (i + 1));
    }

    private static void report(String what, int count, long t0) {
        double s = (System.nanoTime() - t0) / 1e9;
        System.out.printf("%-46s %,9d in %6.2f s  -> %,10.0f / s%n", what, count, s, count / s);
    }
}
