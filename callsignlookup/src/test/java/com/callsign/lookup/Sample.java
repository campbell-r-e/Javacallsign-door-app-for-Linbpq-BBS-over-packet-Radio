package com.callsign.lookup;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** A small made-up FCC zip. Every person, address and number here is invented. */
final class Sample {
    private final Map<String, List<String>> tables = new LinkedHashMap<>();
    private long nextId = 1;
    String created = "Sun Dec 27 09:00:00 EST 2026";
    int countError;

    Sample() {
        for (String code : Layout.tables().keySet()) {
            tables.put(code, new ArrayList<>());
        }
    }

    /** A row of the table with the named fields set and all others empty. */
    static String row(String table, String... namesAndValues) {
        List<Layout.Field> fields = Layout.tables().get(table).fields();
        String[] values = new String[fields.size()];
        java.util.Arrays.fill(values, "");
        values[0] = table;
        for (int i = 0; i < namesAndValues.length; i += 2) {
            String name = namesAndValues[i];
            int at = 0;
            while (!fields.get(at).name().equals(name)) {
                at++;
            }
            values[at] = namesAndValues[i + 1];
        }
        return String.join("|", values);
    }

    Sample add(String table, String line) {
        tables.computeIfAbsent(table, t -> new ArrayList<>()).add(line);
        return this;
    }

    /** One license with its HD, EN and AM rows; returns its identifier. */
    String person(String call, String first, String last, String city, String state, String status) {
        String id = Long.toString(nextId++);
        add("HD", row("HD", "unique_system_identifier", id, "call_sign", call, "license_status", status,
                "grant_date", "01/02/2024", "expired_date", "01/02/2034"));
        add("EN", row("EN", "unique_system_identifier", id, "call_sign", call, "entity_type", "L",
                "first_name", first, "last_name", last, "street_address", id + " Invented Way",
                "city", city, "state", state, "zip_code", "000010000", "applicant_type_code", "I"));
        add("AM", row("AM", "unique_system_identifier", id, "callsign", call, "operator_class", "G"));
        return id;
    }

    String club(String call, String name, String city, String state) {
        String id = Long.toString(nextId++);
        add("HD", row("HD", "unique_system_identifier", id, "call_sign", call, "license_status", "A"));
        add("EN", row("EN", "unique_system_identifier", id, "call_sign", call, "entity_type", "L",
                "entity_name", name, "city", city, "state", state, "zip_code", "00002",
                "applicant_type_code", "B"));
        add("AM", row("AM", "unique_system_identifier", id, "callsign", call));
        return id;
    }

    static Sample basic() {
        Sample sample = new Sample();
        sample.person("ZZ9AAA", "Ada", "Example", "Faketown", "IN", "A");
        sample.person("ZZ9AAB", "Ben", "Example", "Faketown", "IN", "A");
        sample.person("ZZ9OLD", "Cy", "Sample", "Faketown", "IN", "E");
        sample.club("ZZ9CLB", "Faketown Radio Club", "Faketown", "IN");
        return sample;
    }

    Path write(Path zip) throws IOException {
        StringBuilder counts = new StringBuilder("File Creation Date: " + created + "\n");
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(zip))) {
            for (Map.Entry<String, List<String>> table : tables.entrySet()) {
                StringBuilder data = new StringBuilder();
                table.getValue().forEach(line -> data.append(line).append('\n'));
                entry(out, table.getKey() + ".dat", data.toString());
                long lines = data.chars().filter(c -> c == '\n').count() + countError;
                counts.append(lines).append(" /made/up/").append(table.getKey()).append(".dat\n");
            }
            entry(out, "counts", counts.toString());
        }
        return zip;
    }

    private static void entry(ZipOutputStream out, String name, String text) throws IOException {
        out.putNextEntry(new ZipEntry(name));
        out.write(text.getBytes(StandardCharsets.UTF_8));
        out.closeEntry();
    }

    static Updater.Settings settings() {
        Updater.Settings settings = new Updater.Settings();
        settings.minLicenses = 1;
        settings.timeoutMillis = 2000;
        settings.chance = () -> 0.0;
        return settings;
    }

    /** Loads the sample into {@code dir} and returns what the updater said. */
    Updater.Outcome install(Path dir) throws IOException {
        Path zip = write(Files.createDirectories(dir).resolve("sample.zip"));
        return new Updater(new DataDir(dir), settings(), line -> {}).run(false, zip);
    }

    /** Feeds {@code typed} to a door and returns everything it sent. */
    static String door(Path dir, String typed, boolean callsignFirst) {
        return door(dir, typed, callsignFirst, Text.WIDTH);
    }

    static String door(Path dir, String typed, boolean callsignFirst, int width) {
        ByteArrayOutputStream sent = new ByteArrayOutputStream();
        Commands commands = new Commands(new DataDir(dir), java.time.Clock.systemUTC(), 20, width);
        LineInput input = new LineInput(new ByteArrayInputStream(typed.getBytes(StandardCharsets.UTF_8)), 0);
        new Door(commands, input, new PrintStream((OutputStream) sent, true)).run(callsignFirst);
        return sent.toString(StandardCharsets.UTF_8);
    }
}
