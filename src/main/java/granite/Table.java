package granite;

import granite.Ast.ColumnDef;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A table: schema, rows (Object[] per row) and hash indexes kept in sync on every write. */
final class Table {
    /** Hash index from a column value to the rows holding it. */
    static final class Index {
        final String name;
        final int column;
        final boolean unique;
        final Map<Object, List<Object[]>> map = new HashMap<>();

        Index(String name, int column, boolean unique) {
            this.name = name;
            this.column = column;
            this.unique = unique;
        }

        List<Object[]> lookup(Object value) {
            return map.getOrDefault(Values.indexKey(value), List.of());
        }

        void check(Object[] row, String table, String colName) {
            Object v = row[column];
            if (unique && v != null && !lookup(v).isEmpty()) {
                throw new SqlException("UNIQUE constraint failed: " + table + "." + colName + " = " + Values.render(v));
            }
        }

        void add(Object[] row) {
            Object v = row[column];
            if (v != null) map.computeIfAbsent(Values.indexKey(v), k -> new ArrayList<>(1)).add(row);
        }

        void remove(Object[] row) {
            Object v = row[column];
            if (v == null) return;
            List<Object[]> bucket = map.get(Values.indexKey(v));
            if (bucket != null) {
                bucket.removeIf(r -> r == row); // identity: rows are unique objects
                if (bucket.isEmpty()) map.remove(Values.indexKey(v));
            }
        }
    }

    final String name;
    final List<ColumnDef> columns;
    final List<Object[]> rows = new ArrayList<>();
    final Map<String, Index> indexes = new LinkedHashMap<>(); // by column name (lower case)

    Table(String name, List<ColumnDef> columns) {
        this.name = name;
        this.columns = List.copyOf(columns);
        for (int i = 0; i < columns.size(); i++) {
            for (int j = 0; j < i; j++) {
                if (columns.get(i).name().equalsIgnoreCase(columns.get(j).name())) {
                    throw new SqlException("duplicate column " + columns.get(i).name());
                }
            }
            if (columns.get(i).primaryKey()) {
                addIndex(new Index(name + "_pkey", i, true));
            }
        }
        if (columns.stream().filter(ColumnDef::primaryKey).count() > 1) {
            throw new SqlException("table " + name + " has more than one PRIMARY KEY");
        }
    }

    int columnIndex(String col) {
        for (int i = 0; i < columns.size(); i++) {
            if (columns.get(i).name().equalsIgnoreCase(col)) return i;
        }
        return -1;
    }

    int requireColumn(String col) {
        int i = columnIndex(col);
        if (i < 0) throw new SqlException("no column " + col + " in table " + name);
        return i;
    }

    Index indexOn(int column) {
        return indexes.get(columns.get(column).name().toLowerCase());
    }

    void addIndex(Index idx) {
        String key = columns.get(idx.column).name().toLowerCase();
        if (indexes.containsKey(key)) throw new SqlException("column " + columns.get(idx.column).name() + " is already indexed");
        for (Object[] r : rows) {
            idx.check(r, name, columns.get(idx.column).name());
            idx.add(r);
        }
        indexes.put(key, idx);
    }

    void insert(Object[] row) {
        validate(row);
        for (Index idx : indexes.values()) idx.check(row, name, columns.get(idx.column).name());
        rows.add(row);
        for (Index idx : indexes.values()) idx.add(row);
    }

    /** Replace a row's contents in place (keeps object identity for the indexes). */
    void update(Object[] row, Object[] newValues) {
        validate(newValues);
        for (Index idx : indexes.values()) idx.remove(row);
        try {
            for (Index idx : indexes.values()) idx.check(newValues, name, columns.get(idx.column).name());
        } catch (SqlException e) {
            for (Index idx : indexes.values()) idx.add(row); // roll back
            throw e;
        }
        System.arraycopy(newValues, 0, row, 0, row.length);
        for (Index idx : indexes.values()) idx.add(row);
    }

    void delete(List<Object[]> victims) {
        var set = Collections.newSetFromMap(new java.util.IdentityHashMap<Object[], Boolean>());
        set.addAll(victims);
        for (Object[] r : victims) for (Index idx : indexes.values()) idx.remove(r);
        rows.removeIf(set::contains);
    }

    private void validate(Object[] row) {
        for (int i = 0; i < columns.size(); i++) {
            if (row[i] == null && columns.get(i).notNull()) {
                throw new SqlException("NOT NULL constraint failed: " + name + "." + columns.get(i).name());
            }
        }
    }
}
