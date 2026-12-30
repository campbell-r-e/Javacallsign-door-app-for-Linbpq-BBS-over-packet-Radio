package com.callsign.lookup;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.LocalDate;
import java.time.Month;
import java.time.ZoneOffset;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Loads every table of a ULS amateur zip into a new SQLite file and checks the result. */
final class Loader {
    static final class Count {
        long lines;
        long rows;
        long skipped;
        long joined;
        long repaired;
    }

    private static final Pattern COUNT_LINE =
            Pattern.compile("\\s*(\\d+)\\s+(?:\\S*[/\\\\])?([A-Za-z0-9]{2})\\.dat\\s*");
    private static final Pattern CREATED =
            Pattern.compile("File Creation Date:\\s*\\w{3}\\s+(\\w{3})\\s+(\\d+)\\s+[\\d:]+\\s+\\w+\\s+(\\d{4})");
    private static final Pattern DAT = Pattern.compile("(?:.*/)?([A-Za-z0-9]{2})\\.dat", Pattern.CASE_INSENSITIVE);
    /**
     * One narrow row per license with just what a search needs, stored in call sign order. A caller's
     * search then reads neighboring pages instead of jumping about three large tables, which on a slow
     * disk is the difference between a second and half a minute.
     */
    private static final List<String> SEARCH_TABLE = List.of(
            "CREATE TABLE found (id INTEGER, call_sign TEXT COLLATE NOCASE, status TEXT, name TEXT,"
                    + " last_name TEXT COLLATE NOCASE, first_name TEXT COLLATE NOCASE, operator_class TEXT,"
                    + " city TEXT COLLATE NOCASE, state TEXT COLLATE NOCASE, zip_code TEXT, club INTEGER,"
                    + " previous_callsign TEXT COLLATE NOCASE)",
            "INSERT INTO found SELECT h.unique_system_identifier, h.call_sign, h.license_status,"
                    + " coalesce(nullif(trim(coalesce(e.first_name || ' ', '') || coalesce(e.mi || ' ', '')"
                    + " || coalesce(e.last_name || ' ', '') || coalesce(e.suffix, '')), ''), e.entity_name),"
                    + " e.last_name, e.first_name, a.operator_class, e.city, e.state, e.zip_code,"
                    + " CASE WHEN e.applicant_type_code = 'B' THEN 1 END, a.previous_callsign"
                    + " FROM HD h LEFT JOIN EN e ON e.unique_system_identifier = h.unique_system_identifier"
                    + " AND e.entity_type = 'L'"
                    + " LEFT JOIN AM a ON a.unique_system_identifier = h.unique_system_identifier"
                    + " ORDER BY h.call_sign",
            "CREATE INDEX found_call ON found(call_sign)",
            // These hold every column a result line shows, for active licenses (the usual search).
            // A search that includes expired ones reads the whole narrow table instead.
            "CREATE INDEX found_name ON found(last_name, first_name, call_sign, id, name, operator_class,"
                    + " city, state, status) WHERE status = 'A'",
            "CREATE INDEX found_city ON found(state, city, call_sign, id, name, operator_class, status,"
                    + " last_name, first_name) WHERE status = 'A'",
            "CREATE INDEX found_zip ON found(zip_code, call_sign, id, name, operator_class, city, state,"
                    + " status, last_name, first_name) WHERE status = 'A'",
            "CREATE INDEX found_club ON found(state, city, call_sign, id, name, operator_class, status,"
                    + " zip_code, last_name, first_name, club) WHERE club = 1",
            "CREATE INDEX found_previous ON found(previous_callsign) WHERE previous_callsign IS NOT NULL");
    /** For showing one license in full. */
    private static final List<String> INDEXES = List.of(
            "CREATE INDEX hd_id ON HD(unique_system_identifier)",
            "CREATE INDEX en_id ON EN(unique_system_identifier)",
            "CREATE INDEX am_id ON AM(unique_system_identifier)",
            "CREATE INDEX co_id ON CO(unique_system_identifier)",
            "CREATE INDEX hs_id ON HS(unique_system_identifier)",
            "CREATE INDEX la_id ON LA(unique_system_identifier)",
            "CREATE INDEX sc_id ON SC(unique_system_identifier)",
            "CREATE INDEX sf_id ON SF(unique_system_identifier)");
    /** Columns compared without regard to letter case. */
    private static final List<String> NOCASE = List.of("call_sign", "callsign", "previous_callsign",
            "entity_name", "first_name", "last_name", "city", "state");
    private static final List<String> REQUIRED = List.of("HD", "EN", "AM");
    private static final int BATCH = 10_000;

    private final Consumer<String> log;

    Loader(Consumer<String> log) {
        this.log = log;
    }

    /**
     * Builds {@code database} (which must not exist) from {@code zip}. The FCC file date is taken from
     * the counts file, else from {@code fallback}.
     */
    Map<String, Count> load(Path zip, Path database, LocalDate fallback)
            throws IOException, SQLException, BadDataException {
        try (ZipFile archive = new ZipFile(zip.toFile());
                Connection db = Database.create(database)) {
            Map<String, ZipEntry> data = new TreeMap<>();
            Map<String, Long> expected = new LinkedHashMap<>();
            LocalDate date = null;
            for (Enumeration<? extends ZipEntry> e = archive.entries(); e.hasMoreElements(); ) {
                ZipEntry entry = e.nextElement();
                Matcher dat = DAT.matcher(entry.getName());
                if (dat.matches()) {
                    data.put(dat.group(1).toUpperCase(Locale.ROOT), entry);
                } else if (entry.getName().toLowerCase(Locale.ROOT).endsWith("counts")) {
                    date = readCounts(archive, entry, expected);
                } else if (!entry.isDirectory()) {
                    log.accept("Not a data file, not loaded: " + Text.ascii(entry.getName()));
                }
            }
            for (String table : REQUIRED) {
                if (!data.containsKey(table)) {
                    throw new BadDataException("The zip has no " + table + ".dat");
                }
            }
            for (String table : expected.keySet()) {
                if (expected.get(table) > 0 && !data.containsKey(table)) {
                    throw new BadDataException("The counts file lists " + table + ".dat, but it is missing");
                }
            }
            db.setAutoCommit(false);
            Map<String, Count> counts = new LinkedHashMap<>();
            for (Layout.Table table : Layout.tables().values()) {
                createTable(db, table);
            }
            for (Map.Entry<String, ZipEntry> file : data.entrySet()) {
                try (InputStream in = archive.getInputStream(file.getValue())) {
                    Layout.Table table = Layout.tables().get(file.getKey());
                    Count count = table == null ? loadRaw(db, file.getKey(), in) : loadTable(db, table, in);
                    counts.put(file.getKey(), count);
                    check(file.getKey(), count, expected.get(file.getKey()));
                }
                db.commit();
            }
            log.accept("Indexing");
            try (Statement statement = db.createStatement()) {
                for (String index : INDEXES) {
                    statement.execute(index);
                }
                for (String step : SEARCH_TABLE) {
                    statement.execute(step);
                }
            }
            if (expected.isEmpty()) {
                log.accept("No counts file in the zip; line counts were not checked.");
            }
            writeMeta(db, date != null ? date : fallback, counts);
            db.commit();
            db.setAutoCommit(true);
            log.accept("Checking the database");
            try (Statement statement = db.createStatement();
                    ResultSet result = statement.executeQuery("PRAGMA integrity_check")) {
                if (!result.next() || !"ok".equals(result.getString(1))) {
                    throw new BadDataException("The new database failed its integrity check");
                }
            }
            return counts;
        }
    }

    private static void check(String table, Count count, Long expected) throws BadDataException {
        if (expected != null && expected != count.lines) {
            throw new BadDataException(table + ".dat has " + count.lines + " lines but the counts file says "
                    + expected);
        }
        if (count.skipped > 10 && count.skipped > count.lines / 100) {
            throw new BadDataException(table + ".dat: too many bad rows (" + count.skipped + " of "
                    + count.lines + " lines). Has the FCC layout changed?");
        }
    }

    private static LocalDate readCounts(ZipFile archive, ZipEntry entry, Map<String, Long> expected)
            throws IOException {
        LocalDate date = null;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(archive.getInputStream(entry), StandardCharsets.ISO_8859_1))) {
            for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                Matcher count = COUNT_LINE.matcher(line);
                Matcher created = CREATED.matcher(line);
                if (count.matches()) {
                    expected.put(count.group(2).toUpperCase(Locale.ROOT), Long.parseLong(count.group(1)));
                } else if (created.find()) {
                    for (Month month : Month.values()) {
                        if (month.name().startsWith(created.group(1).toUpperCase(Locale.ROOT))) {
                            date = LocalDate.of(Integer.parseInt(created.group(3)), month,
                                    Integer.parseInt(created.group(2)));
                        }
                    }
                }
            }
        }
        return date;
    }

    private static void createTable(Connection db, Layout.Table table) throws SQLException {
        String columns = table.fields().stream()
                .map(f -> f.name() + (f.integer() ? " INTEGER" : " TEXT")
                        + (NOCASE.contains(f.name()) ? " COLLATE NOCASE" : ""))
                .collect(Collectors.joining(", "));
        try (Statement statement = db.createStatement()) {
            statement.execute("CREATE TABLE " + table.code() + " (" + columns + ")");
        }
    }

    private Count loadTable(Connection db, Layout.Table table, InputStream in)
            throws IOException, SQLException {
        Count count = new Count();
        RecordReader reader = new RecordReader(in, table.code());
        int width = table.fields().size();
        String sql = "INSERT INTO " + table.code() + " VALUES (?" + ",?".repeat(width - 1) + ")";
        try (PreparedStatement insert = db.prepareStatement(sql)) {
            for (String record = reader.next(); record != null; record = reader.next()) {
                String[] values = record.split("\\|", -1);
                if (values.length > width) {
                    values = repair(table, values);
                    count.repaired += values == null ? 0 : 1;
                }
                if (values == null || values.length != width || !bind(insert, table, values)) {
                    count.skipped++;
                    continue;
                }
                insert.addBatch();
                if (++count.rows % BATCH == 0) {
                    insert.executeBatch();
                }
            }
            insert.executeBatch();
        }
        finish(table.code(), count, reader);
        return count;
    }

    /** A pipe typed into the free text field gives extra pieces; put them back together. */
    private static String[] repair(Layout.Table table, String[] values) {
        List<Layout.Field> fields = table.fields();
        for (int text = 0; text < fields.size(); text++) {
            if (fields.get(text).freeText()) {
                int extra = values.length - fields.size();
                String[] fixed = new String[fields.size()];
                System.arraycopy(values, 0, fixed, 0, text);
                fixed[text] = String.join("|", List.of(values).subList(text, text + extra + 1));
                System.arraycopy(values, text + extra + 1, fixed, text + 1, fields.size() - text - 1);
                return fixed;
            }
        }
        return null;
    }

    private static boolean bind(PreparedStatement insert, Layout.Table table, String[] values)
            throws SQLException {
        for (int i = 0; i < values.length; i++) {
            String value = values[i].strip();
            if (value.isEmpty()) {
                insert.setNull(i + 1, Types.NULL);
            } else if (table.fields().get(i).integer()) {
                try {
                    insert.setLong(i + 1, Long.parseLong(value));
                } catch (NumberFormatException e) {
                    return false;
                }
            } else {
                insert.setString(i + 1, value);
            }
        }
        return true;
    }

    /** A table we have no layout for is kept line by line, so that nothing is lost. */
    private Count loadRaw(Connection db, String code, InputStream in) throws IOException, SQLException {
        Count count = new Count();
        RecordReader reader = new RecordReader(in, null);
        log.accept("Unknown table " + code + ": kept as whole lines in raw_" + code);
        try (Statement statement = db.createStatement()) {
            statement.execute("CREATE TABLE raw_" + code + " (line TEXT)");
        }
        try (PreparedStatement insert = db.prepareStatement("INSERT INTO raw_" + code + " VALUES (?)")) {
            for (String record = reader.next(); record != null; record = reader.next()) {
                insert.setString(1, record);
                insert.addBatch();
                if (++count.rows % BATCH == 0) {
                    insert.executeBatch();
                }
            }
            insert.executeBatch();
        }
        finish(code, count, reader);
        return count;
    }

    private void finish(String code, Count count, RecordReader reader) {
        count.lines = reader.newlines();
        count.joined = reader.joined();
        count.skipped += reader.discarded();
        log.accept(code + ": " + count.rows + " rows from " + count.lines + " lines, " + count.joined
                + " broken records joined, " + count.repaired + " repaired, " + count.skipped + " skipped");
    }

    private static void writeMeta(Connection db, LocalDate date, Map<String, Count> counts)
            throws SQLException {
        try (Statement statement = db.createStatement()) {
            statement.execute("CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT)");
        }
        Map<String, String> meta = new LinkedHashMap<>();
        meta.put("fcc_date", (date != null ? date : LocalDate.now(ZoneOffset.UTC)).toString());
        counts.forEach((table, c) -> meta.put("rows." + table, c.rows + " rows, " + c.skipped + " skipped"));
        try (PreparedStatement insert = db.prepareStatement("INSERT INTO meta VALUES (?, ?)")) {
            for (Map.Entry<String, String> entry : meta.entrySet()) {
                insert.setString(1, entry.getKey());
                insert.setString(2, entry.getValue());
                insert.execute();
            }
        }
    }

    static LocalDate dateOf(FileTime time) {
        return LocalDate.ofInstant(time.toInstant(), ZoneOffset.UTC);
    }
}
