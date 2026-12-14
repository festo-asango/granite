package granite;

import granite.Ast.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;

/**
 * An in-memory relational database.
 *
 * <pre>{@code
 * Database db = new Database();
 * db.execute("CREATE TABLE users (id INT PRIMARY KEY, name TEXT)");
 * db.execute("INSERT INTO users VALUES (1, 'Ada'), (2, 'Linus')");
 * Result r = db.query("SELECT name FROM users WHERE id = 2");
 * }</pre>
 *
 * Every statement is atomic: if any row of an INSERT/UPDATE fails a constraint,
 * the rows it already changed are rolled back.
 */
public final class Database {
    private final Map<String, Table> tables = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);

    /** Execute one or more ';'-separated statements; returns the last result. */
    public Result execute(String sql) {
        Result last = Result.message("OK");
        for (Statement st : Parser.parseScript(sql)) last = run(st);
        return last;
    }

    /** Execute every statement and return each result. */
    public List<Result> executeAll(String sql) {
        List<Result> out = new ArrayList<>();
        for (Statement st : Parser.parseScript(sql)) out.add(run(st));
        return out;
    }

    public Result query(String sql) {
        return run(Parser.parse(sql));
    }

    public List<String> tableNames() {
        return new ArrayList<>(tables.keySet());
    }

    Table table(String name) {
        Table t = tables.get(name);
        if (t == null) throw new SqlException("no such table: " + name);
        return t;
    }

    private Result run(Statement st) {
        return switch (st) {
            case CreateTable ct -> createTable(ct);
            case CreateIndex ci -> createIndex(ci);
            case DropTable dt -> dropTable(dt);
            case Insert ins -> insert(ins);
            case Select sel -> select(sel, false);
            case Update up -> update(up);
            case Delete del -> delete(del);
            case Explain ex -> explain(ex.statement());
        };
    }

    // ------------------------------------------------------------------- DDL
    private Result createTable(CreateTable ct) {
        if (tables.containsKey(ct.name())) {
            if (ct.ifNotExists()) return Result.message("table " + ct.name() + " already exists, skipped");
            throw new SqlException("table " + ct.name() + " already exists");
        }
        tables.put(ct.name(), new Table(ct.name(), ct.columns()));
        return Result.message("CREATE TABLE " + ct.name());
    }

    private Result createIndex(CreateIndex ci) {
        Table t = table(ci.table());
        int col = t.requireColumn(ci.column());
        t.addIndex(new Table.Index(ci.name(), col, ci.unique()));
        return Result.message("CREATE INDEX " + ci.name() + " ON " + t.name + "(" + t.columns.get(col).name() + ")");
    }

    private Result dropTable(DropTable dt) {
        if (tables.remove(dt.name()) == null && !dt.ifExists()) throw new SqlException("no such table: " + dt.name());
        return Result.message("DROP TABLE " + dt.name());
    }

    // ------------------------------------------------------------------- DML
    private Result insert(Insert ins) {
        Table t = table(ins.table());
        int[] target;
        if (ins.columns() == null) {
            target = new int[t.columns.size()];
            for (int i = 0; i < target.length; i++) target[i] = i;
        } else {
            target = ins.columns().stream().mapToInt(t::requireColumn).toArray();
        }
        Scope empty = new Scope(List.of(), List.of());
        List<Object[]> inserted = new ArrayList<>();
        try {
            for (List<Expr> exprs : ins.rows()) {
                if (exprs.size() != target.length) {
                    throw new SqlException("expected " + target.length + " values, got " + exprs.size());
                }
                Object[] row = new Object[t.columns.size()];
                for (int i = 0; i < target.length; i++) {
                    ColumnDef def = t.columns.get(target[i]);
                    row[target[i]] = Values.coerce(eval(exprs.get(i), empty), def.type(), def.name());
                }
                t.insert(row);
                inserted.add(row);
            }
        } catch (SqlException e) {
            t.delete(inserted); // statement atomicity
            throw e;
        }
        return Result.message(inserted.size() + " row" + (inserted.size() == 1 ? "" : "s") + " inserted");
    }

    private Result update(Update up) {
        Table t = table(up.table());
        Scope scope = new Scope(List.of(t.name), List.of(t));
        Map<Integer, Expr> sets = new LinkedHashMap<>();
        up.assignments().forEach((col, e) -> sets.put(t.requireColumn(col), e));

        List<Object[]> targets = filter(candidates(t, scope, up.where(), null), scope, up.where());
        List<Object[]> newValues = new ArrayList<>();
        for (Object[] row : targets) { // compute everything from the old values first
            scope.current[0] = row;
            Object[] nv = row.clone();
            for (var e : sets.entrySet()) {
                ColumnDef def = t.columns.get(e.getKey());
                nv[e.getKey()] = Values.coerce(eval(e.getValue(), scope), def.type(), def.name());
            }
            newValues.add(nv);
        }
        List<Object[]> before = new ArrayList<>();
        try {
            for (int i = 0; i < targets.size(); i++) {
                before.add(targets.get(i).clone());
                t.update(targets.get(i), newValues.get(i));
            }
        } catch (SqlException e) {
            for (int i = 0; i < before.size(); i++) t.update(targets.get(i), before.get(i));
            throw e;
        }
        return Result.message(targets.size() + " row" + (targets.size() == 1 ? "" : "s") + " updated");
    }

    private Result delete(Delete del) {
        Table t = table(del.table());
        Scope scope = new Scope(List.of(t.name), List.of(t));
        List<Object[]> victims = filter(candidates(t, scope, del.where(), null), scope, del.where());
        t.delete(victims);
        return Result.message(victims.size() + " row" + (victims.size() == 1 ? "" : "s") + " deleted");
    }

    private List<Object[]> filter(List<Object[]> rows, Scope scope, Expr where) {
        if (where == null) return new ArrayList<>(rows);
        List<Object[]> out = new ArrayList<>();
        for (Object[] r : rows) {
            scope.current[0] = r;
            if (Values.isTrue(eval(where, scope))) out.add(r);
        }
        return out;
    }

    // -------------------------------------------------------------- planner
    /**
     * Access path for a single table: if the WHERE clause has a top-level
     * conjunct "indexed_column = constant", use the hash index; else scan.
     */
    private List<Object[]> candidates(Table t, Scope scope, Expr where, List<String> plan) {
        if (where != null) {
            for (Expr c : conjuncts(where)) {
                if (c instanceof Binary b && b.op().equals("=")) {
                    for (Expr[] pair : new Expr[][] {{b.left(), b.right()}, {b.right(), b.left()}}) {
                        if (pair[0] instanceof Column col && isConstant(pair[1])) {
                            int[] ref = scope.tryResolve(col);
                            if (ref != null && ref[0] == 0) {
                                Table.Index idx = t.indexOn(ref[1]);
                                if (idx != null) {
                                    Object key = eval(pair[1], new Scope(List.of(), List.of()));
                                    if (plan != null) {
                                        plan.add("INDEX LOOKUP " + t.name + " USING " + idx.name + " (" + col + " = "
                                                + Values.literal(key) + ")");
                                    }
                                    return idx.lookup(key);
                                }
                            }
                        }
                    }
                }
            }
        }
        if (plan != null) plan.add("FULL SCAN " + t.name + " (" + t.rows.size() + " rows)");
        return t.rows;
    }

    private static List<Expr> conjuncts(Expr e) {
        List<Expr> out = new ArrayList<>();
        if (e instanceof Binary b && b.op().equals("AND")) {
            out.addAll(conjuncts(b.left()));
            out.addAll(conjuncts(b.right()));
        } else {
            out.add(e);
        }
        return out;
    }

    private static boolean isConstant(Expr e) {
        return switch (e) {
            case Literal l -> true;
            case Unary u -> isConstant(u.operand());
            case Binary b -> isConstant(b.left()) && isConstant(b.right());
            default -> false;
        };
    }

    // ---------------------------------------------------------------- SELECT
    private Result explain(Statement st) {
        List<String> plan = new ArrayList<>();
        switch (st) {
            case Select sel -> {
                Result r = select(sel, true);
                plan.addAll(List.of(r.message.split("\n")));
            }
            case Update up -> {
                Table t = table(up.table());
                candidates(t, new Scope(List.of(t.name), List.of(t)), up.where(), plan);
                plan.add("UPDATE " + t.name);
            }
            case Delete del -> {
                Table t = table(del.table());
                candidates(t, new Scope(List.of(t.name), List.of(t)), del.where(), plan);
                plan.add("DELETE FROM " + t.name);
            }
            default -> throw new SqlException("EXPLAIN supports SELECT, UPDATE and DELETE");
        }
        List<Object[]> rows = new ArrayList<>();
        for (String line : plan) rows.add(new Object[] {line});
        return new Result(List.of("plan"), rows, plan.size() + " steps");
    }

    private Result select(Select sel, boolean explainOnly) {
        List<String> plan = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        List<Table> tbls = new ArrayList<>();
        if (sel.from() != null) {
            labels.add(sel.from().label());
            tbls.add(table(sel.from().name()));
            for (Join j : sel.joins()) {
                if (labels.stream().anyMatch(l -> l.equalsIgnoreCase(j.table().label()))) {
                    throw new SqlException("table name " + j.table().label() + " used twice; give it an alias");
                }
                labels.add(j.table().label());
                tbls.add(table(j.table().name()));
            }
        }
        Scope scope = new Scope(labels, tbls);

        // 1. FROM + JOIN + WHERE -> list of tuples (one row per table)
        List<Object[][]> tuples = new ArrayList<>();
        if (tbls.isEmpty()) {
            tuples.add(new Object[0][]);
        } else {
            List<Object[]> base = candidates(tbls.get(0), scope, sel.where(), plan);
            for (int j = 0; j < sel.joins().size(); j++) plan.add(joinPlan(sel.joins().get(j), j + 1, scope));
            if (sel.where() != null) plan.add("FILTER " + show(sel.where()));
            if (!explainOnly) {
                for (Object[] row : base) {
                    Object[][] tuple = new Object[tbls.size()][];
                    tuple[0] = row;
                    join(sel, scope, tuple, 1, tuples);
                }
            }
        }

        boolean aggregate = !sel.groupBy().isEmpty() || sel.having() != null
                || sel.items().stream().anyMatch(i -> i.expr() != null && hasAggregate(i.expr()))
                || sel.orderBy().stream().anyMatch(o -> hasAggregate(o.expr()));
        if (aggregate) {
            plan.add("AGGREGATE" + (sel.groupBy().isEmpty() ? "" : " GROUP BY "
                    + String.join(", ", sel.groupBy().stream().map(Database::show).toList())));
            if (sel.having() != null) plan.add("HAVING " + show(sel.having()));
        }
        if (!sel.orderBy().isEmpty()) {
            plan.add("SORT BY " + String.join(", ", sel.orderBy().stream()
                    .map(o -> show(o.expr()) + (o.descending() ? " DESC" : "")).toList()));
        }
        if (sel.limit() != null || sel.offset() != null) {
            plan.add("LIMIT " + (sel.limit() == null ? "ALL" : sel.limit())
                    + (sel.offset() == null ? "" : " OFFSET " + sel.offset()));
        }
        if (explainOnly) return Result.message(String.join("\n", plan));

        // 2. output columns
        List<String> names = new ArrayList<>();
        List<Function<Object[][], Object>> scalarCols = new ArrayList<>();
        List<Expr> exprCols = new ArrayList<>();
        for (SelectItem item : sel.items()) {
            if (item.star()) {
                if (aggregate) throw new SqlException("SELECT * cannot be combined with GROUP BY or aggregates");
                for (int ti = 0; ti < tbls.size(); ti++) {
                    if (item.starTable() != null && !labels.get(ti).equalsIgnoreCase(item.starTable())) continue;
                    final int fti = ti;
                    for (int ci = 0; ci < tbls.get(ti).columns.size(); ci++) {
                        final int fci = ci;
                        names.add(tbls.get(ti).columns.get(ci).name());
                        scalarCols.add(tp -> tp[fti] == null ? null : tp[fti][fci]);
                        exprCols.add(null);
                    }
                }
                if (item.starTable() != null && labels.stream().noneMatch(l -> l.equalsIgnoreCase(item.starTable()))) {
                    throw new SqlException("no table " + item.starTable() + " in FROM");
                }
            } else {
                names.add(item.alias() != null ? item.alias()
                        : item.expr() instanceof Column c ? c.name() : show(item.expr()));
                Expr e = item.expr();
                scalarCols.add(tp -> {
                    scope.current = tp;
                    return eval(e, scope);
                });
                exprCols.add(e);
            }
        }

        // 3. produce output rows together with their sort keys
        record Out(Object[] row, Object[] keys) {}
        List<Out> out = new ArrayList<>();
        if (aggregate) {
            Map<List<Object>, List<Object[][]>> groups = new LinkedHashMap<>();
            for (Object[][] tp : tuples) {
                scope.current = tp;
                List<Object> key = new ArrayList<>();
                for (Expr g : sel.groupBy()) key.add(Values.indexKey(eval(g, scope)));
                groups.computeIfAbsent(key, k -> new ArrayList<>()).add(tp);
            }
            if (groups.isEmpty() && sel.groupBy().isEmpty()) groups.put(List.of(), List.of()); // COUNT(*) = 0
            for (List<Object[][]> group : groups.values()) {
                if (sel.having() != null && !Values.isTrue(evalGroup(sel.having(), group, scope))) continue;
                Object[] row = new Object[exprCols.size()];
                for (int c = 0; c < row.length; c++) row[c] = evalGroup(exprCols.get(c), group, scope);
                Object[] keys = new Object[sel.orderBy().size()];
                for (int k = 0; k < keys.length; k++) {
                    Integer pos = outputPosition(sel.orderBy().get(k).expr(), sel.items(), names);
                    keys[k] = pos != null ? row[pos] : evalGroup(sel.orderBy().get(k).expr(), group, scope);
                }
                out.add(new Out(row, keys));
            }
        } else {
            for (Object[][] tp : tuples) {
                Object[] row = new Object[scalarCols.size()];
                for (int c = 0; c < row.length; c++) row[c] = scalarCols.get(c).apply(tp);
                Object[] keys = new Object[sel.orderBy().size()];
                for (int k = 0; k < keys.length; k++) {
                    Integer pos = outputPosition(sel.orderBy().get(k).expr(), sel.items(), names);
                    if (pos != null) keys[k] = row[pos];
                    else {
                        scope.current = tp;
                        keys[k] = eval(sel.orderBy().get(k).expr(), scope);
                    }
                }
                out.add(new Out(row, keys));
            }
        }

        // 4. DISTINCT, ORDER BY, OFFSET / LIMIT
        if (sel.distinct()) {
            Set<List<Object>> seen = new HashSet<>();
            out.removeIf(o -> !seen.add(Arrays.stream(o.row()).map(Values::indexKey).toList()));
        }
        if (!sel.orderBy().isEmpty()) {
            Comparator<Out> cmp = (a, b) -> {
                for (int k = 0; k < a.keys().length; k++) {
                    int c = Values.compare(a.keys()[k], b.keys()[k]);
                    if (c != 0) return sel.orderBy().get(k).descending() ? -c : c;
                }
                return 0;
            };
            out.sort(cmp); // stable: ties keep insertion order
        }
        long from = sel.offset() == null ? 0 : sel.offset();
        long to = sel.limit() == null ? Long.MAX_VALUE : from + sel.limit();
        List<Object[]> rows = new ArrayList<>();
        for (int i = (int) Math.min(from, out.size()); i < out.size() && i < to; i++) rows.add(out.get(i).row());
        return new Result(names, rows, rows.size() + " row" + (rows.size() == 1 ? "" : "s"));
    }

    /** ORDER BY 2 or ORDER BY alias refer to an output column. */
    private static Integer outputPosition(Expr e, List<SelectItem> items, List<String> names) {
        if (e instanceof Literal l && l.value() instanceof Long n) {
            if (n < 1 || n > names.size()) throw new SqlException("ORDER BY position " + n + " is out of range");
            return (int) (n - 1);
        }
        if (e instanceof Column c && c.table() == null) {
            for (int i = 0, pos = 0; i < items.size(); i++) {
                SelectItem it = items.get(i);
                if (it.star()) return null; // positions shift with *, keep it simple
                if (it.alias() != null && it.alias().equalsIgnoreCase(c.name())) return pos;
                pos++;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ joins
    private String joinPlan(Join j, int ti, Scope scope) {
        Table.Index idx = joinIndex(j, ti, scope);
        String kind = j.left() ? "LEFT JOIN " : "JOIN ";
        return idx != null
                ? kind + j.table().name() + " USING INDEX " + idx.name + " ON " + show(j.on())
                : kind + j.table().name() + " NESTED LOOP SCAN ON " + show(j.on());
    }

    /** If ON contains "this.indexed_col = earlier.col", return {index, otherSideExpr}. */
    private Object[] joinLookup(Join j, int ti, Scope scope) {
        for (Expr c : conjuncts(j.on())) {
            if (c instanceof Binary b && b.op().equals("=")) {
                for (Expr[] pair : new Expr[][] {{b.left(), b.right()}, {b.right(), b.left()}}) {
                    if (pair[0] instanceof Column col && pair[1] instanceof Column other) {
                        int[] me = scope.tryResolve(col), them = scope.tryResolve(other);
                        if (me != null && them != null && me[0] == ti && them[0] < ti) {
                            Table.Index idx = scope.tables.get(ti).indexOn(me[1]);
                            if (idx != null) return new Object[] {idx, other};
                        }
                    }
                }
            }
        }
        return null;
    }

    private Table.Index joinIndex(Join j, int ti, Scope scope) {
        Object[] l = joinLookup(j, ti, scope);
        return l == null ? null : (Table.Index) l[0];
    }

    private void join(Select sel, Scope scope, Object[][] tuple, int ti, List<Object[][]> out) {
        if (ti == scope.tables.size()) {
            scope.current = tuple;
            if (sel.where() == null || Values.isTrue(eval(sel.where(), scope))) out.add(tuple.clone());
            return;
        }
        Join j = sel.joins().get(ti - 1);
        Object[] lookup = joinLookup(j, ti, scope);
        List<Object[]> candidates;
        if (lookup != null) {
            scope.current = tuple;
            candidates = ((Table.Index) lookup[0]).lookup(eval((Expr) lookup[1], scope));
        } else {
            candidates = scope.tables.get(ti).rows;
        }
        boolean matched = false;
        for (Object[] r : candidates) {
            tuple[ti] = r;
            scope.current = tuple;
            if (Values.isTrue(eval(j.on(), scope))) {
                matched = true;
                join(sel, scope, tuple, ti + 1, out);
            }
        }
        if (!matched && j.left()) { // LEFT JOIN keeps the left row with NULLs
            tuple[ti] = null;
            join(sel, scope, tuple, ti + 1, out);
        }
        tuple[ti] = null;
    }

    // ------------------------------------------------------------ evaluation
    /** Name resolution for columns across the tables in a query. */
    static final class Scope {
        final List<String> labels;
        final List<Table> tables;
        Object[][] current;
        private final Map<Column, int[]> cache = new HashMap<>();

        Scope(List<String> labels, List<Table> tables) {
            this.labels = labels;
            this.tables = tables;
            this.current = new Object[tables.size()][];
        }

        int[] tryResolve(Column c) {
            try {
                return resolve(c);
            } catch (SqlException e) {
                return null;
            }
        }

        int[] resolve(Column c) {
            int[] hit = cache.get(c);
            if (hit != null) return hit;
            int[] found = null;
            for (int ti = 0; ti < tables.size(); ti++) {
                if (c.table() != null && !labels.get(ti).equalsIgnoreCase(c.table())) continue;
                int ci = tables.get(ti).columnIndex(c.name());
                if (ci >= 0) {
                    if (found != null) throw new SqlException("column " + c.name() + " is ambiguous; qualify it");
                    found = new int[] {ti, ci};
                }
            }
            if (found == null) {
                if (c.table() != null && labels.stream().noneMatch(l -> l.equalsIgnoreCase(c.table()))) {
                    throw new SqlException("no table " + c.table() + " in FROM");
                }
                throw new SqlException("no such column: " + c);
            }
            cache.put(c, found);
            return found;
        }
    }

    private Object eval(Expr e, Scope s) {
        return switch (e) {
            case Literal l -> l.value();
            case Column c -> {
                int[] ref = s.resolve(c);
                Object[] row = s.current[ref[0]];
                yield row == null ? null : row[ref[1]];
            }
            case Func f when f.isAggregate() ->
                    throw new SqlException(f.name() + "() is only allowed in SELECT, HAVING or ORDER BY of an aggregate query");
            default -> apply(e, x -> eval(x, s));
        };
    }

    /** Evaluate in an aggregate context: aggregates fold over the group, columns read its first row. */
    private Object evalGroup(Expr e, List<Object[][]> group, Scope s) {
        return switch (e) {
            case Literal l -> l.value();
            case Column c -> {
                if (group.isEmpty()) yield null;
                s.current = group.get(0);
                yield eval(c, s);
            }
            case Func f when f.isAggregate() -> aggregate(f, group, s);
            default -> apply(e, x -> evalGroup(x, group, s));
        };
    }

    private Object aggregate(Func f, List<Object[][]> group, Scope s) {
        if (f.star()) return (long) group.size();
        if (f.args().size() != 1) throw new SqlException(f.name() + "() takes exactly one argument");
        List<Object> vals = new ArrayList<>();
        Set<Object> seen = new HashSet<>();
        for (Object[][] tp : group) {
            s.current = tp;
            Object v = eval(f.args().get(0), s);
            if (v == null) continue; // aggregates ignore NULLs
            if (f.distinct() && !seen.add(Values.indexKey(v))) continue;
            vals.add(v);
        }
        switch (f.name()) {
            case "COUNT":
                return (long) vals.size();
            case "MIN":
            case "MAX": {
                Object best = null;
                for (Object v : vals) {
                    if (best == null) best = v;
                    else {
                        int c = Values.compare(v, best);
                        if (f.name().equals("MIN") ? c < 0 : c > 0) best = v;
                    }
                }
                return best;
            }
            default: { // SUM, AVG
                if (vals.isEmpty()) return null;
                Object sum = 0L;
                for (Object v : vals) sum = Values.arithmetic("+", sum, v);
                if (f.name().equals("SUM")) return sum;
                return ((Number) sum).doubleValue() / vals.size();
            }
        }
    }

    /** Operators and scalar functions, with children evaluated by sub. */
    private Object apply(Expr e, Function<Expr, Object> sub) {
        switch (e) {
            case Unary u -> {
                Object v = sub.apply(u.operand());
                if (u.op().equals("NOT")) {
                    Boolean b = Values.toBool(v);
                    return b == null ? null : !b;
                }
                if (v == null) return null;
                if (v instanceof Long n) {
                    if (n == Long.MIN_VALUE) throw new SqlException("integer overflow");
                    return -n;
                }
                if (v instanceof Double d) return -d;
                throw new SqlException("cannot negate " + Values.typeName(v));
            }
            case Binary b -> {
                switch (b.op()) {
                    case "AND" -> { // three-valued logic: FALSE wins, then NULL
                        Boolean l = Values.toBool(sub.apply(b.left()));
                        if (Boolean.FALSE.equals(l)) return false;
                        Boolean r = Values.toBool(sub.apply(b.right()));
                        if (Boolean.FALSE.equals(r)) return false;
                        return l == null || r == null ? null : true;
                    }
                    case "OR" -> { // TRUE wins, then NULL
                        Boolean l = Values.toBool(sub.apply(b.left()));
                        if (Boolean.TRUE.equals(l)) return true;
                        Boolean r = Values.toBool(sub.apply(b.right()));
                        if (Boolean.TRUE.equals(r)) return true;
                        return l == null || r == null ? null : false;
                    }
                    case "=", "<>", "<", ">", "<=", ">=" -> {
                        return Values.compareOp(b.op(), sub.apply(b.left()), sub.apply(b.right()));
                    }
                    default -> {
                        return Values.arithmetic(b.op(), sub.apply(b.left()), sub.apply(b.right()));
                    }
                }
            }
            case Like l -> {
                Object v = sub.apply(l.value()), p = sub.apply(l.pattern());
                if (v == null || p == null) return null;
                if (!(v instanceof String vs) || !(p instanceof String ps)) throw new SqlException("LIKE needs text");
                return Values.like(vs, ps) != l.negated();
            }
            case IsNull n -> {
                return (sub.apply(n.value()) == null) != n.negated();
            }
            case In in -> {
                Object v = sub.apply(in.value());
                if (v == null) return null;
                boolean sawNull = false;
                for (Expr o : in.options()) {
                    Object ov = sub.apply(o);
                    if (ov == null) sawNull = true;
                    else if (Boolean.TRUE.equals(Values.compareOp("=", v, ov))) return !in.negated();
                }
                return sawNull ? null : in.negated();
            }
            case Between bt -> {
                Object v = sub.apply(bt.value());
                Boolean lo = Values.compareOp(">=", v, sub.apply(bt.low()));
                Boolean hi = Values.compareOp("<=", v, sub.apply(bt.high()));
                if (lo == null || hi == null) return null;
                return (lo && hi) != bt.negated();
            }
            case Func f -> {
                List<Object> args = new ArrayList<>();
                for (Expr a : f.args()) args.add(sub.apply(a));
                return scalar(f.name(), args);
            }
            default -> throw new IllegalStateException("unhandled " + e);
        }
    }

    private static Object scalar(String name, List<Object> a) {
        java.util.function.IntPredicate argc = n -> a.size() == n;
        switch (name) {
            case "COALESCE":
                for (Object v : a) if (v != null) return v;
                return null;
            case "UPPER":
            case "LOWER":
            case "LENGTH":
            case "TRIM": {
                if (!argc.test(1)) throw new SqlException(name + "() takes one argument");
                Object v = a.get(0);
                if (v == null) return null;
                String s = v instanceof String str ? str : Values.render(v);
                return switch (name) {
                    case "UPPER" -> s.toUpperCase();
                    case "LOWER" -> s.toLowerCase();
                    case "TRIM" -> s.trim();
                    default -> (long) s.length();
                };
            }
            case "ABS": {
                if (!argc.test(1)) throw new SqlException("ABS() takes one argument");
                Object v = a.get(0);
                if (v == null) return null;
                if (v instanceof Long n) return Math.abs(n);
                if (v instanceof Double d) return Math.abs(d);
                throw new SqlException("ABS() needs a number");
            }
            case "ROUND": {
                if (a.isEmpty() || a.size() > 2) throw new SqlException("ROUND() takes 1 or 2 arguments");
                if (a.get(0) == null) return null;
                double x = ((Number) a.get(0)).doubleValue();
                long digits = a.size() == 2 ? (Long) a.get(1) : 0;
                return new java.math.BigDecimal(Double.toString(x))
                        .setScale((int) digits, java.math.RoundingMode.HALF_UP).doubleValue();
            }
            case "SUBSTR": {
                if (a.size() < 2 || a.size() > 3) throw new SqlException("SUBSTR(text, start[, length])");
                if (a.get(0) == null) return null;
                String s = (String) a.get(0);
                int start = (int) Math.max(1, (Long) a.get(1)) - 1; // SQL strings are 1-based
                int end = a.size() == 3 ? (int) Math.min(s.length(), start + (Long) a.get(2)) : s.length();
                return start >= s.length() ? "" : s.substring(start, Math.max(start, end));
            }
            case "TYPEOF":
                return Values.typeName(a.get(0));
            default:
                throw new SqlException("no such function: " + name + "()");
        }
    }

    // ------------------------------------------------------------- utilities
    private static boolean hasAggregate(Expr e) {
        return switch (e) {
            case Func f -> f.isAggregate() || f.args().stream().anyMatch(Database::hasAggregate);
            case Unary u -> hasAggregate(u.operand());
            case Binary b -> hasAggregate(b.left()) || hasAggregate(b.right());
            case Like l -> hasAggregate(l.value()) || hasAggregate(l.pattern());
            case IsNull n -> hasAggregate(n.value());
            case In in -> hasAggregate(in.value()) || in.options().stream().anyMatch(Database::hasAggregate);
            case Between b -> hasAggregate(b.value()) || hasAggregate(b.low()) || hasAggregate(b.high());
            default -> false;
        };
    }

    /** SQL-ish text for an expression (column headers, EXPLAIN). */
    static String show(Expr e) {
        return switch (e) {
            case Literal l -> Values.literal(l.value());
            case Column c -> c.toString();
            case Unary u -> u.op().equals("NOT") ? "NOT " + show(u.operand()) : "-" + show(u.operand());
            case Binary b -> show(b.left()) + " " + b.op() + " " + show(b.right());
            case Like l -> show(l.value()) + (l.negated() ? " NOT LIKE " : " LIKE ") + show(l.pattern());
            case IsNull n -> show(n.value()) + (n.negated() ? " IS NOT NULL" : " IS NULL");
            case In in -> show(in.value()) + (in.negated() ? " NOT IN (" : " IN (")
                    + String.join(", ", in.options().stream().map(Database::show).toList()) + ")";
            case Between b -> show(b.value()) + (b.negated() ? " NOT BETWEEN " : " BETWEEN ") + show(b.low())
                    + " AND " + show(b.high());
            case Func f -> f.name() + "(" + (f.star() ? "*" : (f.distinct() ? "DISTINCT " : "")
                    + String.join(", ", f.args().stream().map(Database::show).toList())) + ")";
        };
    }

    // ----------------------------------------------------------- persistence
    /** The whole database as a SQL script that recreates it. */
    public String dump() {
        StringBuilder sb = new StringBuilder("-- granite database dump\n");
        for (Table t : tables.values()) {
            sb.append("CREATE TABLE ").append(t.name).append(" (");
            for (int i = 0; i < t.columns.size(); i++) {
                ColumnDef c = t.columns.get(i);
                if (i > 0) sb.append(", ");
                sb.append(c.name()).append(' ').append(c.type());
                if (c.primaryKey()) sb.append(" PRIMARY KEY");
                else if (c.notNull()) sb.append(" NOT NULL");
            }
            sb.append(");\n");
            for (Table.Index idx : t.indexes.values()) {
                if (idx.name.equals(t.name + "_pkey")) continue;
                sb.append("CREATE ").append(idx.unique ? "UNIQUE " : "").append("INDEX ").append(idx.name)
                        .append(" ON ").append(t.name).append('(').append(t.columns.get(idx.column).name()).append(");\n");
            }
            for (Object[] r : t.rows) {
                sb.append("INSERT INTO ").append(t.name).append(" VALUES (");
                for (int i = 0; i < r.length; i++) sb.append(i > 0 ? ", " : "").append(Values.literal(r[i]));
                sb.append(");\n");
            }
        }
        return sb.toString();
    }

    public void save(Path path) throws IOException {
        Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
        Files.writeString(tmp, dump(), StandardCharsets.UTF_8);
        Files.move(tmp, path, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    }

    public static Database load(Path path) throws IOException {
        Database db = new Database();
        db.execute(Files.readString(path, StandardCharsets.UTF_8));
        return db;
    }

    String schema(String table) {
        Table t = table(table);
        StringBuilder sb = new StringBuilder(t.name).append(" (");
        for (int i = 0; i < t.columns.size(); i++) {
            ColumnDef c = t.columns.get(i);
            sb.append(i > 0 ? ", " : "").append(c.name()).append(' ').append(c.type());
            if (c.primaryKey()) sb.append(" PRIMARY KEY");
            else if (c.notNull()) sb.append(" NOT NULL");
        }
        sb.append(")  -- ").append(t.rows.size()).append(" rows");
        if (!t.indexes.isEmpty()) {
            sb.append(", indexes: ").append(String.join(", ", t.indexes.values().stream().map(i -> i.name).toList()));
        }
        return sb.toString();
    }
}
