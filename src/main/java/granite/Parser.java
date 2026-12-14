package granite;

import granite.Ast.*;
import granite.Lexer.Token;
import granite.Lexer.Type;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Recursive-descent parser. Expression precedence, lowest first:
 * OR, AND, NOT, comparison / LIKE / IN / BETWEEN / IS NULL, + - ||, * / %, unary minus.
 */
final class Parser {
    private final List<Token> tokens;
    private int pos;

    private Parser(String sql) {
        this.tokens = Lexer.tokenize(sql);
    }

    /** Parse a script of semicolon-separated statements. */
    static List<Statement> parseScript(String sql) {
        Parser p = new Parser(sql);
        List<Statement> out = new ArrayList<>();
        while (!p.peek().type().equals(Type.EOF)) {
            if (p.accept(";")) continue;
            out.add(p.statement());
            if (!p.accept(";") && p.peek().type() != Type.EOF) throw p.error("expected ';'");
        }
        return out;
    }

    static Statement parse(String sql) {
        List<Statement> all = parseScript(sql);
        if (all.size() != 1) throw new SqlException("expected exactly one statement, found " + all.size());
        return all.get(0);
    }

    // ---------------------------------------------------------------- helpers
    private Token peek() { return tokens.get(pos); }

    private Token next() { return tokens.get(pos++); }

    private boolean accept(String kw) {
        if (peek().is(kw)) { pos++; return true; }
        return false;
    }

    private void expect(String kw) {
        if (!accept(kw)) throw error("expected '" + kw + "'");
    }

    private SqlException error(String msg) {
        return new SqlException("syntax error: " + msg + " but found " + peek() + " at position " + peek().pos());
    }

    private String identifier() {
        Token t = next();
        if (t.type() != Type.IDENT) {
            pos--;
            throw error("expected a name");
        }
        return t.text();
    }

    // ------------------------------------------------------------- statements
    private Statement statement() {
        if (accept("EXPLAIN")) return new Explain(statement());
        if (accept("SELECT")) return select();
        if (accept("INSERT")) return insert();
        if (accept("UPDATE")) return update();
        if (accept("DELETE")) return delete();
        if (accept("CREATE")) return create();
        if (accept("DROP")) return drop();
        throw error("expected a statement");
    }

    private Statement create() {
        boolean unique = accept("UNIQUE");
        if (accept("INDEX")) {
            String name = identifier();
            expect("ON");
            String table = identifier();
            expect("(");
            String col = identifier();
            expect(")");
            return new CreateIndex(name, table, col, unique);
        }
        if (unique) throw error("expected INDEX after UNIQUE");
        expect("TABLE");
        boolean ifNotExists = false;
        if (accept("IF")) { expect("NOT"); expect("EXISTS"); ifNotExists = true; }
        String name = identifier();
        expect("(");
        List<ColumnDef> cols = new ArrayList<>();
        do {
            String col = identifier();
            ColType type = columnType();
            boolean pk = false, notNull = false;
            while (true) {
                if (accept("PRIMARY")) { expect("KEY"); pk = true; }
                else if (accept("NOT")) { expect("NULL"); notNull = true; }
                else break;
            }
            cols.add(new ColumnDef(col, type, pk, notNull || pk));
        } while (accept(","));
        expect(")");
        return new CreateTable(name, cols, ifNotExists);
    }

    private ColType columnType() {
        Token t = next();
        ColType type = switch (t.text()) {
            case "INT", "INTEGER" -> ColType.INT;
            case "REAL", "FLOAT", "DOUBLE" -> ColType.REAL;
            case "TEXT", "VARCHAR" -> ColType.TEXT;
            case "BOOL", "BOOLEAN" -> ColType.BOOL;
            default -> {
                pos--;
                throw error("expected a column type (INT, REAL, TEXT, BOOL)");
            }
        };
        if (accept("(")) { // VARCHAR(255): accepted, length ignored
            next();
            expect(")");
        }
        return type;
    }

    private Statement drop() {
        expect("TABLE");
        boolean ifExists = false;
        if (accept("IF")) { expect("EXISTS"); ifExists = true; }
        return new DropTable(identifier(), ifExists);
    }

    private Statement insert() {
        expect("INTO");
        String table = identifier();
        List<String> cols = null;
        if (accept("(")) {
            cols = new ArrayList<>();
            do cols.add(identifier()); while (accept(","));
            expect(")");
        }
        expect("VALUES");
        List<List<Expr>> rows = new ArrayList<>();
        do {
            expect("(");
            List<Expr> row = new ArrayList<>();
            do row.add(expr()); while (accept(","));
            expect(")");
            rows.add(row);
        } while (accept(","));
        return new Insert(table, cols, rows);
    }

    private Statement update() {
        String table = identifier();
        expect("SET");
        Map<String, Expr> sets = new LinkedHashMap<>();
        do {
            String col = identifier();
            expect("=");
            sets.put(col, expr());
        } while (accept(","));
        Expr where = accept("WHERE") ? expr() : null;
        return new Update(table, sets, where);
    }

    private Statement delete() {
        expect("FROM");
        String table = identifier();
        Expr where = accept("WHERE") ? expr() : null;
        return new Delete(table, where);
    }

    private TableRef tableRef() {
        String name = identifier();
        String alias = null;
        if (accept("AS")) alias = identifier();
        else if (peek().type() == Type.IDENT) alias = identifier();
        return new TableRef(name, alias);
    }

    private Select select() {
        boolean distinct = accept("DISTINCT");
        List<SelectItem> items = new ArrayList<>();
        do items.add(selectItem()); while (accept(","));

        TableRef from = null;
        List<Join> joins = new ArrayList<>();
        if (accept("FROM")) {
            from = tableRef();
            while (true) {
                boolean left = false;
                if (accept("LEFT")) { accept("OUTER"); left = true; expect("JOIN"); }
                else if (accept("INNER")) expect("JOIN");
                else if (!accept("JOIN")) break;
                TableRef t = tableRef();
                expect("ON");
                joins.add(new Join(t, expr(), left));
            }
        }
        Expr where = accept("WHERE") ? expr() : null;
        List<Expr> groupBy = new ArrayList<>();
        if (accept("GROUP")) {
            expect("BY");
            do groupBy.add(expr()); while (accept(","));
        }
        Expr having = accept("HAVING") ? expr() : null;
        List<OrderItem> orderBy = new ArrayList<>();
        if (accept("ORDER")) {
            expect("BY");
            do {
                Expr e = expr();
                boolean desc = accept("DESC");
                if (!desc) accept("ASC");
                orderBy.add(new OrderItem(e, desc));
            } while (accept(","));
        }
        Long limit = null, offset = null;
        if (accept("LIMIT")) limit = longLiteral();
        if (accept("OFFSET")) offset = longLiteral();
        return new Select(distinct, items, from, joins, where, groupBy, having, orderBy, limit, offset);
    }

    private long longLiteral() {
        Token t = next();
        if (t.type() != Type.INT) { pos--; throw error("expected an integer"); }
        return Long.parseLong(t.text());
    }

    private SelectItem selectItem() {
        if (accept("*")) return new SelectItem(null, null, true, null);
        // t.*
        if (peek().type() == Type.IDENT && tokens.get(pos + 1).is(".") && tokens.get(pos + 2).is("*")) {
            String t = identifier();
            pos += 2;
            return new SelectItem(null, null, true, t);
        }
        Expr e = expr();
        String alias = null;
        if (accept("AS")) alias = identifier();
        else if (peek().type() == Type.IDENT) alias = identifier();
        return new SelectItem(e, alias, false, null);
    }

    // ------------------------------------------------------------ expressions
    Expr expr() { return or(); }

    private Expr or() {
        Expr e = and();
        while (accept("OR")) e = new Binary("OR", e, and());
        return e;
    }

    private Expr and() {
        Expr e = not();
        while (accept("AND")) e = new Binary("AND", e, not());
        return e;
    }

    private Expr not() {
        if (accept("NOT")) return new Unary("NOT", not());
        return comparison();
    }

    private Expr comparison() {
        Expr left = additive();
        while (true) {
            Token t = peek();
            if (t.type() == Type.SYMBOL && List.of("=", "<>", "<", ">", "<=", ">=").contains(t.text())) {
                next();
                left = new Binary(t.text(), left, additive());
                continue;
            }
            if (accept("IS")) {
                boolean neg = accept("NOT");
                expect("NULL");
                left = new IsNull(left, neg);
                continue;
            }
            boolean neg = false;
            int save = pos;
            if (accept("NOT")) neg = true;
            if (accept("LIKE")) { left = new Like(left, additive(), neg); continue; }
            if (accept("BETWEEN")) {
                Expr lo = additive();
                expect("AND");
                left = new Between(left, lo, additive(), neg);
                continue;
            }
            if (accept("IN")) {
                expect("(");
                List<Expr> opts = new ArrayList<>();
                do opts.add(expr()); while (accept(","));
                expect(")");
                left = new In(left, opts, neg);
                continue;
            }
            pos = save;
            return left;
        }
    }

    private Expr additive() {
        Expr e = multiplicative();
        while (true) {
            if (accept("+")) e = new Binary("+", e, multiplicative());
            else if (accept("-")) e = new Binary("-", e, multiplicative());
            else if (accept("||")) e = new Binary("||", e, multiplicative());
            else return e;
        }
    }

    private Expr multiplicative() {
        Expr e = unary();
        while (true) {
            if (accept("*")) e = new Binary("*", e, unary());
            else if (accept("/")) e = new Binary("/", e, unary());
            else if (accept("%")) e = new Binary("%", e, unary());
            else return e;
        }
    }

    private Expr unary() {
        if (accept("-")) return new Unary("-", unary());
        if (accept("+")) return unary();
        return primary();
    }

    private Expr primary() {
        Token t = next();
        switch (t.type()) {
            case INT -> {
                try {
                    return new Literal(Long.parseLong(t.text()));
                } catch (NumberFormatException e) {
                    throw new SqlException("integer literal out of range: " + t.text());
                }
            }
            case REAL -> { return new Literal(Double.parseDouble(t.text())); }
            case STRING -> { return new Literal(t.text()); }
            case KEYWORD -> {
                switch (t.text()) {
                    case "NULL": return new Literal(null);
                    case "TRUE": return new Literal(Boolean.TRUE);
                    case "FALSE": return new Literal(Boolean.FALSE);
                    default: break;
                }
            }
            case IDENT -> {
                if (accept("(")) return call(t.text().toUpperCase(java.util.Locale.ROOT));
                if (accept(".")) return new Column(t.text(), identifier());
                return new Column(null, t.text());
            }
            case SYMBOL -> {
                if (t.text().equals("(")) {
                    Expr e = expr();
                    expect(")");
                    return e;
                }
            }
            default -> { }
        }
        pos--;
        throw error("expected an expression");
    }

    private Expr call(String name) {
        if (accept("*")) {
            expect(")");
            if (!name.equals("COUNT")) throw new SqlException(name + "(*) is not valid; only COUNT(*)");
            return new Func(name, List.of(), true, false);
        }
        boolean distinct = accept("DISTINCT");
        List<Expr> args = new ArrayList<>();
        if (!peek().is(")")) {
            do args.add(expr()); while (accept(","));
        }
        expect(")");
        return new Func(name, args, false, distinct);
    }
}
