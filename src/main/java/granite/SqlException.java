package granite;

/** Any error the user can cause: bad syntax, unknown table, constraint violation... */
public class SqlException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public SqlException(String message) {
        super(message);
    }
}
