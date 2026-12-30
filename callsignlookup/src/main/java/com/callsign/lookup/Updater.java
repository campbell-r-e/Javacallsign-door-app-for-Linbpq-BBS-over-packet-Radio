package com.callsign.lookup;

import java.io.IOException;
import java.net.URI;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.Enumeration;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import java.util.function.DoubleSupplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

/** Gets new FCC data and swaps it in; a failure of any kind leaves the old database in use. */
final class Updater {
    static final URI FCC = URI.create("https://data.fcc.gov/download/pub/uls/complete/l_amat.zip");
    private static final long MAX_LOG = 200_000;

    enum Outcome { UPDATED, UNCHANGED, NOT_DUE, BUSY, FAILED }

    static final class Settings {
        URI url = FCC;
        /** The real file has well over this many licenses; fewer means a damaged release. */
        long minLicenses = 500_000;
        boolean keepZip;
        int timeoutMillis = 60_000;
        Clock clock = Clock.systemUTC();
        DoubleSupplier chance = () -> ThreadLocalRandom.current().nextDouble();
        SpaceProbe space = dir -> Files.getFileStore(dir).getUsableSpace();
    }

    interface SpaceProbe {
        long usable(Path dir) throws IOException;
    }

    private final DataDir dir;
    private final Settings settings;
    private final Consumer<String> console;

    Updater(DataDir dir, Settings settings, Consumer<String> console) {
        this.dir = dir;
        this.settings = settings;
        this.console = console;
    }

    /** {@code file} is a zip already on disk, or null to download. */
    Outcome run(boolean ifDue, Path file) throws IOException {
        Files.createDirectories(dir.root());
        try (FileChannel channel = FileChannel.open(dir.lock(), StandardOpenOption.CREATE,
                        StandardOpenOption.WRITE);
                FileLock lock = tryLock(channel)) {
            if (lock == null) {
                if (!ifDue) {
                    console.accept("Another update is already running.");
                }
                return Outcome.BUSY;
            }
            return runLocked(ifDue, file);
        }
    }

    private static FileLock tryLock(FileChannel channel) throws IOException {
        try {
            return channel.tryLock();
        } catch (OverlappingFileLockException e) {
            return null;
        }
    }

    private Outcome runLocked(boolean ifDue, Path file) throws IOException {
        UpdateState state = UpdateState.read(dir.state());
        Instant now = settings.clock.instant();
        if (ifDue && !state.due(now, Search.dataDate(dir.database()))) {
            return Outcome.NOT_DUE;
        }
        try {
            removeNewDatabase();
            Outcome outcome = file != null ? loadFile(file, state) : download(state);
            state.failures = 0;
            state.lastCheck = now;
            state.write(dir.state());
            return outcome;
        } catch (IOException | SQLException | BadDataException | RuntimeException e) {
            removeNewDatabase();
            if (e instanceof BadDataException || e instanceof ZipException) {
                Files.deleteIfExists(dir.zip());
            }
            log("Update failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            // A file the sysop names by hand says nothing about when to try the download again.
            if (file == null) {
                state.failures++;
                state.lastCheck = now;
                state.nextRetry = now.plus(UpdateState.backoff(state.failures, settings.chance.getAsDouble()));
                state.write(dir.state());
                log("The old data is still in use. Next try after "
                        + DateTimeFormatter.ISO_INSTANT.format(state.nextRetry.truncatedTo(ChronoUnit.MINUTES)));
            }
            return Outcome.FAILED;
        }
    }

    private Outcome loadFile(Path file, UpdateState state)
            throws IOException, SQLException, BadDataException {
        if (!Files.isRegularFile(file)) {
            throw new IOException("No such file: " + file);
        }
        requireSpace(unpackedSize(file) * 13 / 10);
        install(file, Loader.dateOf(Files.getLastModifiedTime(file)));
        state.loaded = "";
        return Outcome.UPDATED;
    }

    private Outcome download(UpdateState state) throws IOException, SQLException, BadDataException {
        Downloader downloader = new Downloader(settings.url, settings.timeoutMillis, this::log);
        Downloader.Remote remote = downloader.head();
        boolean haveDatabase = Files.exists(dir.database());
        if (haveDatabase && remote.key().equals(state.loaded)) {
            log("The FCC file has not changed (" + remote.lastModified() + ").");
            return Outcome.UNCHANGED;
        }
        Path zip = dir.zip();
        boolean kept = Files.exists(zip) && Files.size(zip) == remote.length()
                && Files.exists(zipInfo()) && Files.readString(zipInfo()).equals(remote.key());
        if (!kept) {
            long already = Files.exists(dir.partial()) ? Files.size(dir.partial()) : 0;
            long database = haveDatabase ? Files.size(dir.database()) * 11 / 10 : 0;
            requireSpace(remote.length() - already + Math.max(database, remote.length() * 6));
            log("Downloading " + remote.length() + " bytes dated " + remote.lastModified());
            zip = downloader.fetch(remote, dir);
            Files.writeString(zipInfo(), remote.key());
        }
        requireSpace(unpackedSize(zip) * 13 / 10);
        LocalDate published = LocalDate.from(DateTimeFormatter.RFC_1123_DATE_TIME.parse(remote.lastModified()));
        install(zip, published);
        state.loaded = remote.key();
        if (!settings.keepZip) {
            Files.deleteIfExists(zip);
            Files.deleteIfExists(zipInfo());
        }
        return Outcome.UPDATED;
    }

    private Path zipInfo() {
        return dir.root().resolve("l_amat.zip.info");
    }

    private void requireSpace(long needed) throws IOException {
        long usable = settings.space.usable(dir.root());
        if (usable < needed) {
            throw new IOException("Not enough disk space in " + dir.root() + ": about " + needed / 1_000_000
                    + " MB needed, " + usable / 1_000_000 + " MB free");
        }
    }

    private static long unpackedSize(Path zip) throws IOException {
        try (ZipFile archive = new ZipFile(zip.toFile())) {
            Enumeration<? extends ZipEntry> entries = archive.entries();
            return Collections.list(entries).stream().mapToLong(e -> Math.max(e.getSize(), 0)).sum();
        }
    }

    private void install(Path zip, LocalDate fallbackDate)
            throws IOException, SQLException, BadDataException {
        Map<String, Loader.Count> counts = new Loader(this::log).load(zip, dir.newDatabase(), fallbackDate);
        long licenses = counts.get("HD").rows;
        long before = Search.licenseCount(dir.database());
        if (licenses < settings.minLicenses) {
            throw new BadDataException("Only " + licenses + " licenses; at least " + settings.minLicenses
                    + " expected");
        }
        if (licenses < before * 8 / 10) {
            throw new BadDataException("Only " + licenses + " licenses where the current database has " + before);
        }
        try (FileChannel written = FileChannel.open(dir.newDatabase(), StandardOpenOption.WRITE)) {
            written.force(true);
        }
        // A rename: callers who have the old file open keep reading it, new callers get the new one.
        Files.move(dir.newDatabase(), dir.database(), StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING);
        log("New database in place: " + licenses + " licenses, " + Files.size(dir.database()) + " bytes.");
    }

    private void removeNewDatabase() throws IOException {
        Files.deleteIfExists(dir.newDatabase());
        Files.deleteIfExists(dir.root().resolve("fcc.db.new-journal"));
    }

    /** Appends to the log, which is kept to two files of bounded size. */
    private void log(String message) {
        console.accept(message);
        try {
            if (Files.exists(dir.log()) && Files.size(dir.log()) > MAX_LOG) {
                Files.move(dir.log(), dir.root().resolve("update.log.1"), StandardCopyOption.REPLACE_EXISTING);
            }
            Files.writeString(dir.log(), settings.clock.instant().truncatedTo(ChronoUnit.SECONDS) + " "
                    + message + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            console.accept("Cannot write the log: " + e.getMessage());
        }
    }
}
