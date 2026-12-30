package com.callsign.lookup;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SearchTest {
    @TempDir
    static Path dir;

    @BeforeAll
    static void load() throws IOException {
        Sample sample = Sample.basic();
        for (int i = 0; i < 12; i++) {
            sample.person("ZZ8P" + (char) ('A' + i), "Pat", "Pager", "Longview", "OH", "A");
        }
        String id = sample.person("ZZ7NEW", "Di", "O'Brien", "Faketown", "IN", "A");
        sample.add("AM", Sample.row("AM", "unique_system_identifier", "999", "callsign", "ZZ6X",
                "previous_callsign", "ZZ1NONE"));
        sample.add("HS", Sample.row("HS", "unique_system_identifier", id, "code", "LIISS"));
        sample.person("ZZ5ESC", "Ev\u001b[2J\u0007il", "Jos\u00e9 \u4e00 [x] 100%_", "Faketown", "IN", "A");
        assertEquals(Updater.Outcome.UPDATED, sample.install(dir));
    }

    private static Commands.Reply ask(String command) {
        return new Commands(new DataDir(dir), Clock.systemUTC(), 20).answer(command);
    }

    private static String text(String command) {
        Commands.Reply reply = ask(command);
        List<String> lines = new ArrayList<>(reply.header());
        lines.addAll(reply.lines());
        return String.join("\n", lines);
    }

    @Test
    void normalLookupShowsTheMailingAddress() {
        String text = text("zz9aaa");
        assertTrue(text.contains("Ada Example"), text);
        assertTrue(text.contains("1 Invented Way"), text);
        assertTrue(text.contains("Faketown IN 00001-0000"), text);
        assertTrue(text.contains("Class: General"), text);
        assertTrue(text.contains("ZZ9AAA  Active"), text);
    }

    @Test
    void listLineIsShortAndCarriesNoAddress() {
        String text = text("name example");
        assertEquals("2 matches.\nZZ9AAA  Ada Example, General, Faketown IN, Active\n"
                + "ZZ9AAB  Ben Example, General, Faketown IN, Active", text);
    }

    @Test
    void eachKindOfSearch() {
        assertTrue(text("ZZ9A*").startsWith("2 matches."));
        assertTrue(text("ZZ9A?B").startsWith("1 match."));
        assertTrue(text("ZZ9AA?").startsWith("2 matches."));
        assertTrue(text("NAME Example, Ben").contains("ZZ9AAB"));
        assertFalse(text("NAME Example Ben").contains("ZZ9AAA"));
        assertTrue(text("NAME Exa*").startsWith("2 matches."));
        assertTrue(text("name o'brien").contains("ZZ7NEW"));
        assertTrue(text("CITY faketown, in").contains("ZZ9CLB"));
        assertTrue(text("CITY Longview OH").startsWith("12 matches."));
        assertTrue(text("ZIP 00002").contains("ZZ9CLB"));
        assertTrue(text("CLUB radio").contains("Faketown Radio Club"));
        assertTrue(text("CLUB IN").startsWith("1 match."));
        assertTrue(text("CLUB Faketown, IN").startsWith("1 match."));
        assertTrue(text("CLUB 00002").startsWith("1 match."));
        assertTrue(text("OLD ZZ1NONE").startsWith("No active"));
        assertTrue(text("H").contains("NAME SMITH"));
        assertTrue(text("hello").startsWith("Unknown command."));
    }

    @Test
    void expiredOnlyWithAll() {
        assertTrue(text("ZZ9OLD").startsWith("No active license"));
        assertTrue(text("ALL ZZ9OLD").contains("ZZ9OLD  Expired"));
        assertFalse(text("NAME Sample").contains("ZZ9OLD"));
        assertTrue(text("ALL NAME Sample").contains("ZZ9OLD"));
    }

    @Test
    void wildcardsAndInjectionAreOnlyText() {
        assertTrue(text("name %").startsWith("Type NAME"));
        assertTrue(text("name %%").startsWith("No active"));
        assertTrue(text("name ___").startsWith("No active"));
        assertTrue(text("name 'OR'1'='1").startsWith("No active"));
        assertTrue(text("city x'); DROP TABLE HD; --, IN").startsWith("No active"));
        assertTrue(text("club %%%").startsWith("No active"));
        assertTrue(text("ZZ[9]*").startsWith("Unknown command."));
        assertTrue(text("*").startsWith("Give a call sign"));
        assertTrue(text("Z*").startsWith("Give a call sign"));
        assertEquals("[[]a]*", Search.glob("[a]*"));
        assertTrue(text("ZZ9AAA").contains("Ada"), "the table is still there");
    }

    @Test
    void controlAndNonAsciiCharactersInDataNeverPrinted() {
        String text = text("ZZ5ESC") + text("FULL ZZ5ESC") + text("ZIP 00001");
        assertTrue(text.chars().allMatch(c -> c == '\n' || c >= 32 && c < 127), text);
        assertTrue(text.contains("Ev[2Jil Jose ? [x] 100%_"), text);
    }

    @Test
    void doorPagesAListAndAnswersMore() {
        String out = Sample.door(dir, "city longview, oh\rM\r\nm\nm\nbye\n", false);
        assertTrue(out.contains("12 matches.\nZZ8PA"), out);
        assertTrue(out.contains("ZZ8PE  Pat Pager, General, Longview OH, Active\n7 more lines. M for more."), out);
        assertTrue(out.contains("2 more lines. M for more."), out);
        assertTrue(out.contains("ZZ8PL"), out);
        assertTrue(out.contains("Nothing more."), out);
        assertTrue(out.endsWith("73\n"), out);
    }

    @Test
    void doorGreetsShowsDataAgeAndLineWidth() {
        String out = Sample.door(dir, "zz9zz\nfull zz7new\nh\nq\n", true);
        assertTrue(out.startsWith("Hello ZZ9ZZ\n"), out);
        assertTrue(out.contains("FCC data of Dec 27, 2026"), out);
        assertTrue(out.lines().allMatch(line -> line.length() <= Text.WIDTH), out);
    }

    @Test
    void doorEndsAtEndOfInputAndIgnoresControlCharacters() {
        String out = Sample.door(dir, "Z\u0001Z\u001b9AAA\u0007\n", false);
        assertTrue(out.contains("Ada Example"), out);
        assertTrue(out.endsWith("\n"), out);
        assertTrue(Sample.door(dir, "", false).endsWith("\n"));
        assertTrue(Sample.door(dir, "", true).isEmpty());
        assertTrue(Sample.door(dir, "ZZ9AAA", false).contains("Ada Example"), "no newline at the end");
    }

    @Test
    void veryLongLinesAreCut() {
        String out = Sample.door(dir, "x".repeat(100_000) + "\nb\n", false);
        assertTrue(out.contains("Unknown command."), out);
        assertTrue(out.length() < 1000, "not echoed");
        LineInput input = new LineInput(new java.io.ByteArrayInputStream("y".repeat(5000).getBytes()), 0);
        assertEquals(LineInput.MAX, input.next().length());
    }

    @Test
    void idleCallerIsDropped() throws IOException {
        try (java.io.PipedInputStream silent = new java.io.PipedInputStream(new java.io.PipedOutputStream())) {
            LineInput input = new LineInput(silent, 100);
            assertEquals(null, input.next());
            assertTrue(input.timedOut());
        }
    }

    @Test
    void moreThanTheLimitSaysSo(@TempDir Path other) throws IOException {
        Sample sample = new Sample();
        for (int i = 0; i < Search.MAX_MATCHES + 5; i++) {
            sample.person("ZZ" + i, "A", "Crowd", "Big", "TX", "A");
        }
        sample.install(other);
        Commands.Reply reply = new Commands(new DataDir(other), Clock.systemUTC(), 20).answer("name crowd");
        assertTrue(reply.header().get(0).startsWith("Over 1000 matches"));
        assertEquals(1000, reply.lines().size());
    }

    @Test
    void noDatabaseYet(@TempDir Path empty) throws IOException {
        assertTrue(Sample.door(empty, "ZZ9AAA\n", false).contains("No FCC data yet"));
        try (var files = Files.list(empty)) {
            assertEquals(0, files.count(), "the door writes nothing");
        }
    }

    @Test
    void oldDataIsMarked() {
        java.time.LocalDate fcc = java.time.LocalDate.of(2026, 12, 27);
        assertEquals("FCC data of Dec 27, 2026", Text.dataAge(fcc, fcc.plusDays(30)));
        assertEquals("FCC data of Dec 27, 2026 (over 30 days old)", Text.dataAge(fcc, fcc.plusDays(31)));
    }
}
