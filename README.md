# 🪨 granite

**A small relational SQL database written from scratch in modern Java 21: its own
lexer, parser, query planner, hash indexes, joins, aggregates and transactional
statements. Zero dependencies.**

![CI](https://github.com/festo-asango/granite/actions/workflows/ci.yml/badge.svg)
![Java](https://img.shields.io/badge/Java-21-orange?logo=openjdk&logoColor=white)
![Dependencies](https://img.shields.io/badge/dependencies-JDK%20only-brightgreen)
![License](https://img.shields.io/badge/license-MIT-green)

```
granite> SELECT c.name, COUNT(*) AS orders, SUM(o.qty * p.price) AS revenue
    ...> FROM orders o
    ...> JOIN customers c ON c.id = o.customer_id
    ...> JOIN products p ON p.id = o.product_id
    ...> GROUP BY c.name ORDER BY revenue DESC;
+---------+--------+---------+
| name    | orders | revenue |
+---------+--------+---------+
| Amani   |      2 |  1018.0 |
| Wanjiru |      3 |   539.5 |
| Brian   |      1 |    82.5 |
| Otieno  |      1 |   24.75 |
+---------+--------+---------+
4 rows

granite> EXPLAIN SELECT p.name FROM orders o JOIN products p ON p.id = o.product_id
    ...> WHERE o.customer_id = 3;
+----------------------------------------------------------------+
| plan                                                           |
+----------------------------------------------------------------+
| INDEX LOOKUP orders USING orders_customer (o.customer_id = 3)  |
| JOIN products USING INDEX products_pkey ON p.id = o.product_id |
| FILTER o.customer_id = 3                                       |
+----------------------------------------------------------------+
```

## SQL support

| | |
|---|---|
| **DDL** | `CREATE TABLE [IF NOT EXISTS]` with `INT REAL TEXT BOOL`, `PRIMARY KEY`, `NOT NULL`; `CREATE [UNIQUE] INDEX`; `DROP TABLE [IF EXISTS]` |
| **DML** | multi-row `INSERT` (with or without a column list), `UPDATE … SET … WHERE`, `DELETE … WHERE` |
| **Queries** | `SELECT [DISTINCT]`, `*` and `t.*`, expressions with aliases, `WHERE`, `INNER` / `LEFT JOIN … ON` (any number), `GROUP BY`, `HAVING`, `ORDER BY` (expressions, aliases or positions, `ASC`/`DESC`), `LIMIT` / `OFFSET` |
| **Aggregates** | `COUNT(*)`, `COUNT([DISTINCT] x)`, `SUM`, `AVG`, `MIN`, `MAX`, all skipping NULLs as the standard requires |
| **Operators** | `+ - * / %`, `\|\|`, `= <> != < > <= >=`, `AND OR NOT`, `LIKE`, `IN`, `BETWEEN`, `IS [NOT] NULL` |
| **Functions** | `UPPER LOWER LENGTH TRIM SUBSTR ABS ROUND COALESCE TYPEOF` |
| **Tooling** | `EXPLAIN`, interactive shell with `.tables .schema .open .save .read .dump .timer` |

## How it works

```mermaid
flowchart LR
    SQL[SQL text] --> LEX[Lexer] --> PAR[Recursive-descent parser] --> AST[(AST: sealed records)]
    AST --> PLAN{Planner}
    PLAN -- "col = const on an indexed column" --> IDX[hash index lookup]
    PLAN -- otherwise --> SCAN[full scan]
    IDX & SCAN --> JOIN[joins: index nested loop or nested loop]
    JOIN --> WHERE[filter] --> AGG[group / aggregate / HAVING] --> SORT[sort] --> LIM[limit] --> OUT[Result]
```

- **Parser.** Hand-written recursive descent with SQL precedence
  (`OR < AND < NOT < comparisons < + - || < * / % < unary`). The AST uses Java 21
  **sealed interfaces and records**, and the executor uses **pattern-matching `switch`**,
  so the compiler checks every node type is handled.
- **Three-valued logic.** `NULL = NULL` is `NULL`, `NULL AND FALSE` is `FALSE`,
  `NULL OR TRUE` is `TRUE`, and `WHERE` keeps a row only when its condition is `TRUE`. These
  are the rules real databases follow, and most toy databases get them wrong.
- **Indexes.** Primary keys get a unique hash index automatically; `CREATE INDEX` adds more.
  Every `INSERT`, `UPDATE` and `DELETE` keeps them in sync, including when a statement rolls back.
- **Planner.** A top-level conjunct `indexed_column = constant` becomes an index lookup, and
  a join whose `ON` matches an indexed column becomes an index nested-loop join. `EXPLAIN`
  shows the choice.
- **Atomic statements.** If row 500 of an `INSERT` or `UPDATE` violates a constraint, rows 1–499
  are rolled back, indexes included.
- **Persistence.** `.save` writes the database as a SQL script (atomically, through a temp file
  and rename), and `.open` replays it.

## Performance

`./build.sh bench` on a 2-core VM (JDK 21), 100,000 rows:

| Operation | Throughput |
|---|---|
| `INSERT` (1,000-row statements) | ~192,000 rows/s |
| `SELECT … WHERE id = ?`, including parsing and planning each query | ~52,000 queries/s |
| `GROUP BY` over the full table | ~48 ms per query |

## Build and run

Only a JDK 21+ is needed, with no Maven or Gradle:

```bash
./build.sh test                       # compile with -Xlint:all -Werror, package, run tests
java -jar granite.jar                 # interactive shell
java -jar granite.jar examples/shop.sql
java -jar granite.jar -db shop.db     # open a database file, autosaved on exit
```

Or embed it:

```java
Database db = new Database();
db.execute("CREATE TABLE users (id INT PRIMARY KEY, name TEXT NOT NULL)");
db.execute("INSERT INTO users VALUES (1, 'Ada'), (2, 'Linus')");
Result r = db.query("SELECT name FROM users WHERE id = 2");
System.out.println(r.cell(0, 0));   // Linus
```

## Testing

75 checks across 11 suites (`./build.sh test`), with no test framework needed:

- lexer edge cases, precedence, arithmetic, overflow and division-by-zero errors
- the **NULL truth tables** for `AND`, `OR`, `NOT`, `IN` and comparisons
- ordering (NULLs first), `DISTINCT`, aliases, positions, `LIMIT`/`OFFSET`
- aggregates on empty input (`COUNT(*) = 0`, `SUM = NULL`), `HAVING`, `COUNT(DISTINCT)`
- inner, left and self joins, and ambiguous-column detection
- constraints and **atomic rollback**, checking the indexes stay consistent afterwards
- planner choices via `EXPLAIN`, and indexes following `UPDATE`
- **differential testing:** 3,000 random inserts, updates, deletes and queries run against an
  indexed and an unindexed copy of the same table, and every result must match
- save/load round trip, including indexes and quoted strings

CI compiles with every lint warning as an error and runs everything on Linux, macOS and Windows
with JDK 21 and 23.

## Roadmap

- [ ] Subqueries (`IN (SELECT …)`, derived tables)
- [ ] B-tree indexes for range scans (`<`, `BETWEEN`, `ORDER BY` without sorting)
- [ ] `BEGIN` / `COMMIT` / `ROLLBACK` across statements
- [ ] A page-based on-disk format instead of SQL-dump persistence

## License

MIT
