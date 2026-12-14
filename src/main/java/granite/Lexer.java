package granite;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Splits SQL text into tokens. Keywords are case-insensitive; identifiers keep their case. */
final class Lexer {
    enum Type { KEYWORD, IDENT, INT, REAL, STRING, SYMBOL, EOF }

    record Token(Type type, String text, int pos) {
        boolean is(String keywordOrSymbol) {
            return (type == Type.KEYWORD || type == Type.SYMBOL) && text.equals(keywordOrSymbol);
        }

        @Override
        public String toString() {
            return type == Type.EOF ? "end of input" : "'" + text + "'";
        }
    }

    static final Set<String> KEYWORDS = Set.of(
            "SELECT", "FROM", "WHERE", "AND", "OR", "NOT", "INSERT", "INTO", "VALUES", "CREATE", "TABLE",
            "DROP", "IF", "EXISTS", "UPDATE", "SET", "DELETE", "ORDER", "BY", "ASC", "DESC", "LIMIT",
            "OFFSET", "GROUP", "HAVING", "AS", "JOIN", "INNER", "LEFT", "OUTER", "ON", "DISTINCT", "NULL",
            "IS", "IN", "LIKE", "BETWEEN", "TRUE", "FALSE", "PRIMARY", "KEY", "INDEX", "INT", "INTEGER",
            "REAL", "FLOAT", "DOUBLE", "TEXT", "VARCHAR", "BOOL", "BOOLEAN", "EXPLAIN", "UNIQUE");

    private Lexer() {}

    static List<Token> tokenize(String sql) {
        List<Token> out = new ArrayList<>();
        int i = 0, n = sql.length();
        while (i < n) {
            char c = sql.charAt(i);
            if (Character.isWhitespace(c)) { i++; continue; }
            if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') { // -- comment
                while (i < n && sql.charAt(i) != '\n') i++;
                continue;
            }
            int start = i;
            if (Character.isLetter(c) || c == '_') {
                while (i < n && (Character.isLetterOrDigit(sql.charAt(i)) || sql.charAt(i) == '_')) i++;
                String word = sql.substring(start, i);
                String upper = word.toUpperCase(Locale.ROOT);
                out.add(KEYWORDS.contains(upper) ? new Token(Type.KEYWORD, upper, start) : new Token(Type.IDENT, word, start));
            } else if (c == '"') { // quoted identifier
                i++;
                while (i < n && sql.charAt(i) != '"') i++;
                if (i >= n) throw new SqlException("unterminated quoted identifier at " + start);
                out.add(new Token(Type.IDENT, sql.substring(start + 1, i), start));
                i++;
            } else if (Character.isDigit(c) || (c == '.' && i + 1 < n && Character.isDigit(sql.charAt(i + 1)))) {
                boolean real = false;
                while (i < n && Character.isDigit(sql.charAt(i))) i++;
                if (i < n && sql.charAt(i) == '.') {
                    real = true;
                    i++;
                    while (i < n && Character.isDigit(sql.charAt(i))) i++;
                }
                if (i < n && (sql.charAt(i) == 'e' || sql.charAt(i) == 'E')) {
                    real = true;
                    i++;
                    if (i < n && (sql.charAt(i) == '+' || sql.charAt(i) == '-')) i++;
                    while (i < n && Character.isDigit(sql.charAt(i))) i++;
                }
                out.add(new Token(real ? Type.REAL : Type.INT, sql.substring(start, i), start));
            } else if (c == '\'') { // string literal, '' escapes a quote
                StringBuilder sb = new StringBuilder();
                i++;
                while (true) {
                    if (i >= n) throw new SqlException("unterminated string starting at " + start);
                    char d = sql.charAt(i);
                    if (d == '\'') {
                        if (i + 1 < n && sql.charAt(i + 1) == '\'') { sb.append('\''); i += 2; continue; }
                        i++;
                        break;
                    }
                    sb.append(d);
                    i++;
                }
                out.add(new Token(Type.STRING, sb.toString(), start));
            } else {
                String two = i + 1 < n ? sql.substring(i, i + 2) : "";
                if (two.equals("<=") || two.equals(">=") || two.equals("<>") || two.equals("!=") || two.equals("||")) {
                    out.add(new Token(Type.SYMBOL, two.equals("!=") ? "<>" : two, start));
                    i += 2;
                } else if ("(),;*=<>+-/%.".indexOf(c) >= 0) {
                    out.add(new Token(Type.SYMBOL, String.valueOf(c), start));
                    i++;
                } else {
                    throw new SqlException("unexpected character '" + c + "' at " + i);
                }
            }
        }
        out.add(new Token(Type.EOF, "", n));
        return out;
    }
}
