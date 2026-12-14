package granite;

import java.util.List;
import java.util.Map;

/** The syntax tree, as Java 21 sealed interfaces and records. */
final class Ast {
    private Ast() {}

    // ------------------------------------------------------------ expressions
    sealed interface Expr permits Literal, Column, Unary, Binary, Like, IsNull, In, Between, Func {}

    record Literal(Object value) implements Expr {}

    /** table may be null for an unqualified column. */
    record Column(String table, String name) implements Expr {
        @Override
        public String toString() {
            return table == null ? name : table + "." + name;
        }
    }

    record Unary(String op, Expr operand) implements Expr {}

    record Binary(String op, Expr left, Expr right) implements Expr {}

    record Like(Expr value, Expr pattern, boolean negated) implements Expr {}

    record IsNull(Expr value, boolean negated) implements Expr {}

    record In(Expr value, List<Expr> options, boolean negated) implements Expr {}

    record Between(Expr value, Expr low, Expr high, boolean negated) implements Expr {}

    /** Scalar or aggregate function call. star marks COUNT(*). */
    record Func(String name, List<Expr> args, boolean star, boolean distinct) implements Expr {
        static final java.util.Set<String> AGGREGATES = java.util.Set.of("COUNT", "SUM", "AVG", "MIN", "MAX");

        boolean isAggregate() {
            return AGGREGATES.contains(name);
        }
    }

    // ------------------------------------------------------------- statements
    sealed interface Statement permits CreateTable, CreateIndex, DropTable, Insert, Select, Update, Delete, Explain {}

    enum ColType { INT, REAL, TEXT, BOOL }

    record ColumnDef(String name, ColType type, boolean primaryKey, boolean notNull) {}

    record CreateTable(String name, List<ColumnDef> columns, boolean ifNotExists) implements Statement {}

    record CreateIndex(String name, String table, String column, boolean unique) implements Statement {}

    record DropTable(String name, boolean ifExists) implements Statement {}

    /** columns is null when the statement lists none (all columns, in order). */
    record Insert(String table, List<String> columns, List<List<Expr>> rows) implements Statement {}

    record TableRef(String name, String alias) {
        String label() {
            return alias != null ? alias : name;
        }
    }

    record Join(TableRef table, Expr on, boolean left) {}

    /** star=true with expr=null is "*", or "t.*" when starTable is set. */
    record SelectItem(Expr expr, String alias, boolean star, String starTable) {}

    record OrderItem(Expr expr, boolean descending) {}

    record Select(boolean distinct, List<SelectItem> items, TableRef from, List<Join> joins, Expr where,
                  List<Expr> groupBy, Expr having, List<OrderItem> orderBy, Long limit, Long offset)
            implements Statement {}

    record Update(String table, Map<String, Expr> assignments, Expr where) implements Statement {}

    record Delete(String table, Expr where) implements Statement {}

    record Explain(Statement statement) implements Statement {}
}
