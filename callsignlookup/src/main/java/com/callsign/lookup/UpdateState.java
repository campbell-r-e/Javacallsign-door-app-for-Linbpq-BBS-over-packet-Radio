package com.callsign.lookup;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Properties;

/** What the updater remembers between runs, and the rule for when to try again. */
final class UpdateState {
    static final Duration AGE_DUE = Duration.ofDays(7);
    /** Once the data is a week old, look again this often until the FCC publishes. */
    static final Duration RECHECK = Duration.ofHours(20);

    String loaded = "";
    Instant lastCheck = Instant.EPOCH;
    int failures;
    Instant nextRetry = Instant.EPOCH;

    static UpdateState read(Path file) {
        UpdateState state = new UpdateState();
        Properties p = new Properties();
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            p.load(reader);
            state.loaded = p.getProperty("loaded", "");
            state.lastCheck = Instant.ofEpochMilli(Long.parseLong(p.getProperty("lastCheck", "0")));
            state.failures = Integer.parseInt(p.getProperty("failures", "0"));
            state.nextRetry = Instant.ofEpochMilli(Long.parseLong(p.getProperty("nextRetry", "0")));
        } catch (IOException | IllegalArgumentException e) {
            // Missing or damaged: behave as if nothing is known, which only means checking again.
            return new UpdateState();
        }
        return state;
    }

    void write(Path file) throws IOException {
        Properties p = new Properties();
        p.setProperty("loaded", loaded);
        p.setProperty("lastCheck", Long.toString(lastCheck.toEpochMilli()));
        p.setProperty("failures", Integer.toString(failures));
        p.setProperty("nextRetry", Long.toString(nextRetry.toEpochMilli()));
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        try (Writer writer = Files.newBufferedWriter(temporary, StandardCharsets.UTF_8)) {
            p.store(writer, "callsign-lookup update state");
        }
        Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /** {@code dataDate} is null when there is no database yet. */
    boolean due(Instant now, LocalDate dataDate) {
        if (failures > 0) {
            return !now.isBefore(nextRetry);
        }
        if (dataDate == null) {
            return true;
        }
        boolean old = !now.isBefore(dataDate.atStartOfDay(ZoneOffset.UTC).toInstant().plus(AGE_DUE));
        return old && !now.isBefore(lastCheck.plus(RECHECK));
    }

    /** 1, 2, 4, 8, 16 hours, then daily, plus up to a quarter more by chance. */
    static Duration backoff(int failures, double chance) {
        long hours = Math.min(24, 1L << Math.min(Math.max(failures - 1, 0), 5));
        long seconds = hours * 3600;
        return Duration.ofSeconds(seconds + (long) (seconds / 4 * chance));
    }
}
