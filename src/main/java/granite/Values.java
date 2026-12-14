package granite;

import granite.Ast.ColType;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Runtime values are Long, Double, String, Boolean or null.
 * Comparisons follow SQL three-valued logic: anything compared with NULL is NULL (unknown).
 */
final class Values {
    private Values() {}

    static boolean isNumber(Object v) {
        return v instanceof Long || v instanceof Double;
    }

    /** Total order used by ORDER BY and indexes: NULL < numbers < text < booleans. */
    static int compare(Object a, Object b) {
        if (a == null || b == null) return a == null ? (b == null ? 0 : -1) : 1;
        if (isNumber(a) && isNumber(b)) {
            if (a instanceof Long x && b instanceof Long y) return Long.compare(x, y);
            return Double.compare(((Number) a).doubleValue(), ((Number) b).doubleValue());
        }
        int ra = rank(a), rb = rank(b);
        if (ra != rb) return Integer.compare(ra, rb);
        if (a instanceof String x) return x.compareTo((String) b);
        return Boolean.compare((Boolean) a, (Boolean) b);
    }

    private static int rank(Object v) {
        return isNumber(v) ? 0 : v instanceof String ? 1 : 2;
    }

    /** SQL comparison: returns null if either side is NULL. */
    static Boolean compareOp(String op, Object a, Object b) {
        if (a == null || b == null) return null;
        if (isNumber(a) != isNumber(b) && !(a instanceof Boolean && b instanceof Boolean)) {
            throw new SqlException("cannot compare " + typeName(a) + " with " + typeName(b));
        }
        int c = compare(a, b);
        return switch (op) {
            case "=" -> c == 0;
            case "<>" -> c != 0;
            case "<" -> c < 0;
            case ">" -> c > 0;
            case "<=" -> c <= 0;
            case ">=" -> c >= 0;
            default -> throw new IllegalStateException(op);
        };
    }

    static Object arithmetic(String op, Object a, Object b) {
        if (op.equals("||")) return a == null || b == null ? null : render(a) + render(b);
        if (a == null || b == null) return null;
        if (!isNumber(a) || !isNumber(b)) {
            throw new SqlException("operator " + op + " needs numbers, got " + typeName(a) + " and " + typeName(b));
        }
        if (a instanceof Long x && b instanceof Long y) {
            try {
                return switch (op) {
                    case "+" -> Math.addExact(x, y);
                    case "-" -> Math.subtractExact(x, y);
                    case "*" -> Math.multiplyExact(x, y);
                    case "/" -> {
                        if (y == 0) throw new SqlException("division by zero");
                        yield x / y; // integer division, as in SQLite and PostgreSQL
                    }
                    case "%" -> {
                        if (y == 0) throw new SqlException("division by zero");
                        yield x % y;
                    }
                    default -> throw new IllegalStateException(op);
                };
            } catch (ArithmeticException e) {
                throw new SqlException("integer overflow in " + x + " " + op + " " + y);
            }
        }
        double x = ((Number) a).doubleValue(), y = ((Number) b).doubleValue();
        return switch (op) {
            case "+" -> x + y;
            case "-" -> x - y;
            case "*" -> x * y;
            case "/" -> {
                if (y == 0) throw new SqlException("division by zero");
                yield x / y;
            }
            case "%" -> x % y;
            default -> throw new IllegalStateException(op);
        };
    }

    /** NULL-aware truth test: WHERE keeps a row only when the condition is TRUE. */
    static boolean isTrue(Object v) {
        return Boolean.TRUE.equals(v);
    }

    static Boolean toBool(Object v) {
        if (v == null) return null;
        if (v instanceof Boolean b) return b;
        throw new SqlException("expected a boolean, got " + typeName(v));
    }

    static boolean like(String value, String pattern) {
        StringBuilder re = new StringBuilder();
        for (char c : pattern.toCharArray()) {
            if (c == '%') re.append(".*");
            else if (c == '_') re.append('.');
            else re.append(Pattern.quote(String.valueOf(c)));
        }
        return Pattern.compile(re.toString(), Pattern.CASE_INSENSITIVE | Pattern.DOTALL).matcher(value).matches();
    }

    /** Coerce a value to a column type on INSERT/UPDATE. */
    static Object coerce(Object v, ColType type, String column) {
        if (v == null) return null;
        return switch (type) {
            case INT -> {
                if (v instanceof Long) yield v;
                if (v instanceof Double d && d == Math.rint(d) && !d.isInfinite()) yield d.longValue();
                throw new SqlException("column " + column + " is INT, got " + typeName(v) + " " + render(v));
            }
            case REAL -> {
                if (isNumber(v)) yield ((Number) v).doubleValue();
                throw new SqlException("column " + column + " is REAL, got " + typeName(v));
            }
            case TEXT -> {
                if (v instanceof String) yield v;
                throw new SqlException("column " + column + " is TEXT, got " + typeName(v) + " (quote it)");
            }
            case BOOL -> {
                if (v instanceof Boolean) yield v;
                throw new SqlException("column " + column + " is BOOL, got " + typeName(v));
            }
        };
    }

    static String typeName(Object v) {
        if (v == null) return "NULL";
        if (v instanceof Long) return "INT";
        if (v instanceof Double) return "REAL";
        if (v instanceof String) return "TEXT";
        return "BOOL";
    }

    /** Display form. Whole REALs keep a ".0" so the type stays visible. */
    static String render(Object v) {
        if (v == null) return "NULL";
        if (v instanceof Double d) {
            if (d == Math.rint(d) && Math.abs(d) < 1e15) return String.format(Locale.ROOT, "%.1f", d);
            String s = String.format(Locale.ROOT, "%.10g", d);
            return s.contains("e") ? s : s.replaceAll("0+$", "").replaceAll("\\.$", ".0");
        }
        if (v instanceof Boolean b) return b ? "TRUE" : "FALSE";
        return v.toString();
    }

    /** SQL literal form, used by the dump. */
    static String literal(Object v) {
        if (v instanceof String s) return "'" + s.replace("'", "''") + "'";
        if (v instanceof Double d) return Double.toString(d);
        return render(v);
    }

    /** Index key: 1 and 1.0 must land in the same bucket. */
    static Object indexKey(Object v) {
        if (v instanceof Double d && d == Math.rint(d) && Math.abs(d) < 9e15) return d.longValue();
        return v;
    }
}
