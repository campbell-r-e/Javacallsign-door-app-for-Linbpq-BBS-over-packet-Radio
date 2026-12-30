package com.callsign.lookup;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LoaderTest {
    @TempDir
    Path dir;

    private final List<String> said = new ArrayList<>();

    private Updater.Outcome load(Sample sample, Updater.Settings settings) throws IOException {
        Path zip = sample.write(dir.resolve("sample.zip"));
        return new Updater(new DataDir(dir), settings, said::add).run(false, zip);
    }

    private String query(String sql) throws SQLException {
        try (Connection db = Database.openReadOnly(dir.resolve("fcc.db"));
                Statement statement = db.createStatement();
                ResultSet result = statement.executeQuery(sql)) {
            return result.next() ? result.getString(1) : null;
        }
    }

    @Test
    void readerJoinsBrokenRecordsAndCountsStrayLines() throws IOException {
        byte[] data = "stray\r\nCO|1|a\r\nb\r\n\r\nc|d\r\nCO|2|caf\u00e9\nCO|3|x"
                .getBytes(StandardCharsets.UTF_8);
        RecordReader reader = new RecordReader(new ByteArrayInputStream(data), "CO");
        assertEquals("CO|1|a\nb\n\nc|d", reader.next());
        assertEquals("CO|2|caf\u00e9", reader.next());
        assertEquals("CO|3|x", reader.next());
        assertNull(reader.next());
        assertEquals(6, reader.newlines());
        assertEquals(1, reader.joined());
        assertEquals(1, reader.discarded());
        byte[] latin = "CO|4|caf\u00e9\n".getBytes(StandardCharsets.ISO_8859_1);
        assertEquals("CO|4|caf\u00e9", new RecordReader(new ByteArrayInputStream(latin), "CO").next());
    }

    @Test
    void brokenBadAndOddRows() throws Exception {
        Sample sample = Sample.basic();
        sample.add("CO", "CO|1||ZZ9AAA|01/01/2020|a comment broken\nover two \"lines||");
        sample.add("CO", "CO|1||ZZ9AAA|01/01/2020|a pipe | inside||");
        sample.add("CO", "CO|1|too short");
        sample.add("EN", "EN|not a number|||||||||||||||||||||||||||||");
        sample.add("HS", "HS|1||ZZ9AAA|01/01/2020|LIISS|one field too many");
        sample.add("XX", "XX|an unknown table");
        assertEquals(Updater.Outcome.UPDATED, load(sample, Sample.settings()));
        assertEquals("2", query("SELECT count(*) FROM CO"));
        assertEquals("a comment broken\nover two \"lines",
                query("SELECT description FROM CO ORDER BY rowid LIMIT 1"));
        assertEquals("a pipe | inside", query("SELECT description FROM CO ORDER BY rowid DESC LIMIT 1"));
        assertEquals("XX|an unknown table", query("SELECT line FROM raw_XX"));
        assertEquals("2026-12-27", query("SELECT value FROM meta WHERE key = 'fcc_date'"));
        assertEquals("2 rows, 1 skipped", query("SELECT value FROM meta WHERE key = 'rows.CO'"));
        assertEquals("4 rows, 1 skipped", query("SELECT value FROM meta WHERE key = 'rows.EN'"));
        assertEquals("0 rows, 1 skipped", query("SELECT value FROM meta WHERE key = 'rows.HS'"));
        assertTrue(said.stream().anyMatch(l -> l.startsWith("CO: 2 rows from 4 lines, 1 broken records joined, "
                + "1 repaired, 1 skipped")), said.toString());
    }

    @Test
    void failedUpdateKeepsTheOldDatabase() throws Exception {
        Sample.basic().install(dir);
        byte[] before = Files.readAllBytes(dir.resolve("fcc.db"));

        Sample wrongCounts = Sample.basic();
        wrongCounts.countError = 1;
        assertEquals(Updater.Outcome.FAILED, load(wrongCounts, Sample.settings()));

        Sample damaged = Sample.basic();
        for (int i = 0; i < 20; i++) {
            damaged.add("HD", "HD|1|wrong layout");
        }
        assertEquals(Updater.Outcome.FAILED, load(damaged, Sample.settings()));

        Updater.Settings strict = Sample.settings();
        strict.minLicenses = 100;
        assertEquals(Updater.Outcome.FAILED, load(Sample.basic(), strict));

        Sample shrunk = new Sample();
        shrunk.person("ZZ9AAA", "Ada", "Example", "Faketown", "IN", "A");
        assertEquals(Updater.Outcome.FAILED, load(shrunk, Sample.settings()));

        Path junk = Files.writeString(dir.resolve("junk.zip"), "this is not a zip file");
        assertEquals(Updater.Outcome.FAILED,
                new Updater(new DataDir(dir), Sample.settings(), said::add).run(false, junk));

        org.junit.jupiter.api.Assertions.assertArrayEquals(before, Files.readAllBytes(dir.resolve("fcc.db")));
        assertFalse(Files.exists(dir.resolve("fcc.db.new")), "leftover removed");
        assertTrue(Files.readString(dir.resolve("update.log")).contains("Update failed"));
    }

    @Test
    void leftoverFromAKilledUpdateIsRemoved() throws Exception {
        Files.writeString(dir.resolve("fcc.db.new"), "half a database");
        assertEquals(Updater.Outcome.UPDATED, load(Sample.basic(), Sample.settings()));
        assertFalse(Files.exists(dir.resolve("fcc.db.new")));
    }

    @Test
    void searchesGoOnDuringAnUpdateAndSeeTheNewDataAfter() throws Exception {
        Sample.basic().install(dir);
        Sample next = Sample.basic();
        next.person("ZZ9NEW", "Nia", "Newcomer", "Faketown", "IN", "A");
        Path zip = next.write(dir.resolve("next.zip"));
        try (Search open = Search.open(dir.resolve("fcc.db"), 20)) {
            Updater updater = new Updater(new DataDir(dir), Sample.settings(), line -> {
                // Runs in the middle of the load: the old database must answer.
                assertTrue(Sample.door(dir, "ZZ9AAA\n", false).contains("Ada Example"));
                said.add(line);
            });
            assertEquals(Updater.Outcome.UPDATED, updater.run(false, zip));
            assertEquals(1, open.byCall("ZZ9AAA", false).matches().size(), "old connection still works");
            assertEquals(0, open.byCall("ZZ9NEW", false).matches().size());
        }
        assertTrue(said.size() > 5);
        assertTrue(Sample.door(dir, "ZZ9NEW\n", false).contains("Nia Newcomer"));
    }
}
