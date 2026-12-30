package com.callsign.lookup;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FullRecordTest {
    @Test
    void everyFieldOfEveryTableAppears(@TempDir Path dir) throws IOException {
        Sample sample = new Sample();
        List<String> expected = new ArrayList<>();
        for (Layout.Table table : Layout.tables().values()) {
            List<String> pairs = new ArrayList<>();
            int n = 0;
            for (Layout.Field field : table.fields()) {
                n++;
                String value = switch (field.name()) {
                    case "record_type" -> table.code();
                    case "unique_system_identifier" -> "424242";
                    case "call_sign", "callsign" -> "ZZ9ALL";
                    case "license_status" -> "A";
                    case "entity_type" -> "L";
                    default -> field.integer() ? Integer.toString(7000 + n) : "v" + table.code() + n;
                };
                if (n > 1) {
                    pairs.add(field.name());
                    pairs.add(value);
                }
                String shown = field.name().equals("license_status") ? "Active"
                        : field.name().equals("entity_type") ? "Licensee or Assignee" : value;
                expected.add(field.label() + ": " + shown);
            }
            sample.add(table.code(), Sample.row(table.code(), pairs.toArray(String[]::new)));
        }
        sample.install(dir);

        Commands.Reply reply = new Commands(new DataDir(dir), Clock.systemUTC(), 20).answer("FULL ZZ9ALL");
        String all = String.join(" ", reply.lines()).replaceAll("\\s+", " ");
        for (String field : expected) {
            assertTrue(all.contains(field), "missing " + field);
        }
        String door = Sample.door(dir, "full zz9all\n" + "m\n".repeat(30), false);
        assertTrue(door.contains("more lines. M for more."));
        assertTrue(door.contains("Nothing more."));
    }

    @Test
    void codesAreWordsAndUnknownCodesStayRaw() {
        org.junit.jupiter.api.Assertions.assertEquals("Amateur Extra", Codes.decode("class", "E"));
        org.junit.jupiter.api.Assertions.assertEquals("Amateur Club", Codes.decode("applicant", "B"));
        org.junit.jupiter.api.Assertions.assertEquals("QQ", Codes.decode("history", "QQ"));
        org.junit.jupiter.api.Assertions.assertEquals("Yes", Codes.decode("yn", "Y"));
    }

    @Test
    void emptyFieldsAreLeftOut(@TempDir Path dir) throws IOException {
        Sample.basic().install(dir);
        String all = String.join("\n",
                new Commands(new DataDir(dir), Clock.systemUTC(), 20).answer("FULL ZZ9AAA").lines());
        assertTrue(!all.contains("Email") && !all.contains("-- History"), all);
    }
}
