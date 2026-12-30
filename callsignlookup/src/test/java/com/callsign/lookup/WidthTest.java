package com.callsign.lookup;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WidthTest {
    @TempDir
    static Path dir;

    @BeforeAll
    static void load() throws IOException {
        Sample sample = Sample.basic();
        for (int i = 0; i < 7; i++) {
            sample.person("ZZ8W" + (char) ('A' + i), "Maximiliana-Josephine", "Longname",
                    "North Little Faketown", "IN", "A");
        }
        sample.person("ZZ9AAA", "Ada", "Example", "Faketown", "IN", "C");
        sample.install(dir);
    }

    private static void fits(String out, int width) {
        out.lines().forEach(line -> assertTrue(line.length() <= width, line.length() + ": " + line));
    }

    @Test
    void nothingIsWiderThanFortyColumns() {
        String out = Sample.door(dir, "zz9opr\nh\nm\nname longname\nm\nzz9aaa\nfull zz9aaa\nm\nm\nall full zz9aaa\n"
                + "m\nm\nm\nhello\ncity x\nzz9ab\nZ*\nclub radio\nb\n",
                true, 40);
        fits(out, 40);
        fits(Sample.door(dir, "x".repeat(200) + "\nb\n", true, 40), 40);
        assertTrue(out.contains("M more, H help, B bye."), out);
    }

    @Test
    void aNarrowResultKeepsClassCityStateAndStatus() {
        String out = Sample.door(dir, "name longname\nb\n", false, 40);
        assertTrue(out.contains("ZZ8WA  Maximiliana-Josephine Longname\n"
                + "  General, North Little Faketown IN,\n  Active\n"), out);
        assertEquals(5, out.lines().filter(line -> line.startsWith("ZZ8W")).count(), "five matches a page");
        assertTrue(out.contains("6 more lines. M for more."), out);
    }

    @Test
    void shortResultsStayOnOneLineAndWideOnesAreUnchanged() {
        assertTrue(Sample.door(dir, "club radio\n", false, 40)
                .contains("ZZ9CLB  Faketown Radio Club\n  Faketown IN, Active\n"));
        String normal = Sample.door(dir, "name longname\n", false);
        assertTrue(normal.contains("ZZ8WA  Maximiliana-Josephine Longna, General, North Little Faketown IN, Active\n"),
                normal);
        assertTrue(Sample.door(dir, "name longname\n", false, 132)
                .contains("Maximiliana-Josephine Longname, General, North Little Faketown IN, Active\n"));
        fits(Sample.door(dir, "h\nname longname\nfull zz9aaa\n", false, 132), 132);
    }

    @Test
    void theCommandLineTakesAWidthAndRejectsBadOnes() {
        ByteArrayOutputStream sent = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(sent, true);
        String[] narrow = {"--data", dir.toString(), "--width", "40", "lookup", "name", "longname"};
        assertEquals(Main.OK, Main.run(narrow, out));
        fits(sent.toString(), 40);
        for (String bad : new String[] {"39", "133", "wide", "-40"}) {
            assertEquals(Main.USAGE, Main.run(new String[] {"--width", bad, "lookup", "W1AW"}, out), bad);
        }
    }
}
