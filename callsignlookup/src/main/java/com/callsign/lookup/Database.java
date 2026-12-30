package com.callsign.lookup;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import org.sqlite.ProgressHandler;
import org.sqlite.SQLiteConfig;

/** Opens the SQLite files: writable for the loader, read only and time limited for callers. */
final class Database {
    private Database() {}

    static Connection create(Path file) throws SQLException {
        Connection db = new SQLiteConfig().createConnection("jdbc:sqlite:" + file.toAbsolutePath());
        try (Statement statement = db.createStatement()) {
            // No journal is needed: a half built file is thrown away, and it is synced before the swap.
            statement.execute("PRAGMA journal_mode = OFF");
            statement.execute("PRAGMA synchronous = OFF");
            statement.execute("PRAGMA cache_size = -65536");
        }
        return db;
    }

    static Connection openReadOnly(Path file) throws SQLException {
        SQLiteConfig config = new SQLiteConfig();
        config.setReadOnly(true);
        return config.createConnection("jdbc:sqlite:" + file.toAbsolutePath());
    }

    /** Makes any statement still running after this many seconds fail. */
    static void limitTime(Connection db, int seconds) throws SQLException {
        long deadline = System.nanoTime() + seconds * 1_000_000_000L;
        ProgressHandler.setHandler(db, 1000, new ProgressHandler() {
            @Override
            protected int progress() {
                return System.nanoTime() > deadline ? 1 : 0;
            }
        });
    }
}
