package granite;

import java.util.ArrayList;
import java.util.List;

/** The outcome of one statement: a table of rows, or just a message. */
public final class Result {
    public final List<String> columns;
    public final List<Object[]> rows;
    public final String message;

    Result(List<String> columns, List<Object[]> rows, String message) {
        this.columns = columns;
        this.rows = rows;
        this.message = message;
    }

    static Result message(String msg) {
        return new Result(List.of(), List.of(), msg);
    }

    /** Value at (row, column) as its display string, handy in tests. */
    public String cell(int row, int col) {
        return Values.render(rows.get(row)[col]);
    }

    /** Render as an ASCII table, like the psql / sqlite3 shells. */
    public String format() {
        if (columns.isEmpty()) return message;
        int n = columns.size();
        int[] width = new int[n];
        List<String[]> cells = new ArrayList<>();
        for (int c = 0; c < n; c++) width[c] = columns.get(c).length();
        for (Object[] r : rows) {
            String[] s = new String[n];
            for (int c = 0; c < n; c++) {
                s[c] = Values.render(r[c]);
                width[c] = Math.max(width[c], s[c].length());
            }
            cells.add(s);
        }
        StringBuilder sep = new StringBuilder("+");
        for (int w : width) sep.append("-".repeat(w + 2)).append('+');
        StringBuilder out = new StringBuilder(sep).append('\n').append('|');
        for (int c = 0; c < n; c++) out.append(' ').append(pad(columns.get(c), width[c], false)).append(" |");
        out.append('\n').append(sep).append('\n');
        for (int i = 0; i < cells.size(); i++) {
            out.append('|');
            for (int c = 0; c < n; c++) {
                boolean numeric = Values.isNumber(rows.get(i)[c]);
                out.append(' ').append(pad(cells.get(i)[c], width[c], numeric)).append(" |");
            }
            out.append('\n');
        }
        out.append(sep).append('\n').append(message);
        return out.toString();
    }

    private static String pad(String s, int w, boolean right) {
        String fill = " ".repeat(w - s.length());
        return right ? fill + s : s + fill;
    }

    @Override
    public String toString() {
        return format();
    }
}
