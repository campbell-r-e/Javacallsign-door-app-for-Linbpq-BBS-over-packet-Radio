package com.callsign.lookup;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The searches. Caller input only ever reaches SQL as a bound parameter. */
final class Search implements AutoCloseable {
    static final int MAX_MATCHES = 1000;
    private static final String PREFIX_END = "\uffff";

    private static final String SELECT = "SELECT id, call_sign, name, operator_class, city, state, status,"
            + " last_name, first_name FROM found WHERE ";
    /** Matches, and whether there were more than the limit. */
    record Result(List<Match> matches, boolean truncated) {}

    private final Connection db;

    private Search(Connection db) {
        this.db = db;
    }

    static Search open(Path database, int seconds) throws SQLException {
        Connection db = Database.openReadOnly(database);
        Database.limitTime(db, seconds);
        return new Search(db);
    }

    /** An exact call sign, or a pattern where * is any run of characters and ? is one. */
    Result byCall(String pattern, boolean all) throws SQLException {
        String call = pattern.toUpperCase(java.util.Locale.ROOT);
        int wildcard = firstWildcard(call);
        if (wildcard == call.length()) {
            return run("call_sign = ?", all, byCallOrder(), call);
        }
        String prefix = call.substring(0, wildcard);
        return run("call_sign >= ? AND call_sign < ? AND call_sign GLOB ?", all, byCallOrder(),
                prefix, prefix + PREFIX_END, glob(call));
    }

    static int firstWildcard(String text) {
        int i = 0;
        while (i < text.length() && text.charAt(i) != '*' && text.charAt(i) != '?') {
            i++;
        }
        return i;
    }

    /** Keeps * and ? as wildcards; every other GLOB special is matched literally. */
    static String glob(String pattern) {
        return pattern.replace("[", "[[]");
    }

    /** Last name exactly, or its start when it ends in *; first name by its start. */
    Result byName(String last, String first, boolean all) throws SQLException {
        List<String> values = new ArrayList<>();
        String where;
        if (last.endsWith("*")) {
            String prefix = last.substring(0, last.length() - 1);
            where = "last_name >= ? AND last_name < ?";
            values.add(prefix);
            values.add(prefix + PREFIX_END);
        } else {
            where = "last_name = ?";
            values.add(last);
        }
        if (!first.isEmpty()) {
            where += " AND first_name >= ? AND first_name < ?";
            values.add(first);
            values.add(first + PREFIX_END);
        }
        return run(where, all, Comparator.comparing(Match::sortName, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(Match::call), values.toArray(String[]::new));
    }

    Result byCity(String city, String state, boolean all) throws SQLException {
        return run("state = ? AND city = ?", all, byCallOrder(), state, city);
    }

    Result byZip(String zip, boolean all) throws SQLException {
        return run("zip_code >= ? AND zip_code < ?", all, byCallOrder(), zip, zip + PREFIX_END);
    }

    private static final String CLUB = "club = 1";

    Result clubsByName(String words, boolean all) throws SQLException {
        return run(CLUB + " AND instr(lower(name), lower(?)) > 0", all, byCallOrder(), words);
    }

    /** {@code city} may be empty, for every club in the state. */
    Result clubsByPlace(String city, String state, boolean all) throws SQLException {
        return city.isEmpty()
                ? run(CLUB + " AND state = ?", all, byCallOrder(), state)
                : run(CLUB + " AND state = ? AND city = ?", all, byCallOrder(), state, city);
    }

    Result clubsByZip(String zip, boolean all) throws SQLException {
        // The + keeps SQLite to the small club index rather than the ZIP code one.
        return run(CLUB + " AND +zip_code >= ? AND +zip_code < ?", all, byCallOrder(), zip, zip + PREFIX_END);
    }

    Result byPreviousCall(String call, boolean all) throws SQLException {
        return run("previous_callsign = ?", all, byCallOrder(), call);
    }

    private static Comparator<Match> byCallOrder() {
        return Comparator.comparing(Match::call)
                .thenComparing(m -> !m.status().equals("A"))
                .thenComparing(Match::id, Comparator.reverseOrder());
    }

    private Result run(String where, boolean all, Comparator<Match> order, String... values)
            throws SQLException {
        String sql = SELECT + where + (all ? "" : " AND status = 'A'")
                + " LIMIT " + (MAX_MATCHES + 1);
        List<Match> matches = new ArrayList<>();
        try (PreparedStatement query = db.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) {
                query.setString(i + 1, values[i]);
            }
            try (ResultSet row = query.executeQuery()) {
                while (row.next()) {
                    matches.add(match(row));
                }
            }
        }
        boolean truncated = matches.size() > MAX_MATCHES;
        if (truncated) {
            matches.remove(MAX_MATCHES);
        }
        matches.sort(order);
        return new Result(matches, truncated);
    }

    private static Match match(ResultSet row) throws SQLException {
        return new Match(row.getLong("id"), orEmpty(row.getString("call_sign")), orEmpty(row.getString("name")),
                orEmpty(row.getString("operator_class")), orEmpty(row.getString("city")),
                orEmpty(row.getString("state")), orEmpty(row.getString("status")),
                orEmpty(row.getString("last_name")) + " " + orEmpty(row.getString("first_name")));
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }

    /** Every row of one table for a license, each as the non-empty fields in file order. */
    List<Map<String, String>> rows(Layout.Table table, long id) throws SQLException {
        List<Map<String, String>> rows = new ArrayList<>();
        try (PreparedStatement query = db.prepareStatement(
                "SELECT * FROM " + table.code() + " WHERE unique_system_identifier = ? ORDER BY rowid")) {
            query.setLong(1, id);
            try (ResultSet result = query.executeQuery()) {
                ResultSetMetaData columns = result.getMetaData();
                while (result.next()) {
                    Map<String, String> row = new LinkedHashMap<>();
                    for (int i = 1; i <= columns.getColumnCount(); i++) {
                        String value = result.getString(i);
                        if (value != null) {
                            row.put(columns.getColumnName(i), value);
                        }
                    }
                    rows.add(row);
                }
            }
        }
        return rows;
    }

    LocalDate dataDate() throws SQLException {
        return LocalDate.parse(value("SELECT value FROM meta WHERE key = 'fcc_date'"));
    }

    private String value(String sql) throws SQLException {
        try (Statement statement = db.createStatement();
                ResultSet result = statement.executeQuery(sql)) {
            if (!result.next()) {
                throw new SQLException("The database is incomplete");
            }
            return result.getString(1);
        }
    }

    /** The FCC date of a database file, or null if there is no readable one. */
    static LocalDate dataDate(Path database) {
        if (!Files.exists(database)) {
            return null;
        }
        try (Search search = open(database, 60)) {
            return search.dataDate();
        } catch (SQLException | java.time.DateTimeException e) {
            return null;
        }
    }

    /** How many licenses a database holds; 0 if there is no readable one. */
    static long licenseCount(Path database) throws IOException {
        if (!Files.exists(database)) {
            return 0;
        }
        try (Search search = open(database, 600)) {
            return Long.parseLong(search.value("SELECT count(*) FROM HD"));
        } catch (SQLException e) {
            return 0;
        }
    }

    @Override
    public void close() throws SQLException {
        db.close();
    }
}
