package com.callsign.lookup;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Downloads, against a web server on this machine. */
class UpdateTest {
    private static final String SUNDAY = "Sun, 27 Dec 2026 14:00:00 GMT";

    @TempDir
    Path dir;

    private HttpServer server;
    private byte[] body;
    private String lastModified = SUNDAY;
    private volatile int status = 200;
    private volatile int cutAfter = -1;
    private volatile CountDownLatch hold;
    private final CountDownLatch started = new CountDownLatch(1);
    private final List<String> requests = new ArrayList<>();
    private final List<String> said = new ArrayList<>();
    private final Updater.Settings settings = Sample.settings();
    private Instant now = Instant.parse("2026-12-30T12:00:00Z");

    @BeforeEach
    void serve(@TempDir Path source) throws IOException {
        body = Files.readAllBytes(Sample.basic().write(source.resolve("l_amat.zip")));
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/l_amat.zip", this::handle);
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
        settings.url = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/l_amat.zip");
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        String range = exchange.getRequestHeaders().getFirst("Range");
        synchronized (requests) {
            requests.add(method + (range == null ? "" : " " + range));
        }
        assertEquals("callsign-lookup/1.0", exchange.getRequestHeaders().getFirst("User-Agent"));
        if (exchange.getRequestHeaders().containsKey("Accept-Encoding")) {
            status = 403; // As data.fcc.gov does.
        }
        if (status != 200) {
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
            return;
        }
        exchange.getResponseHeaders().set("Last-Modified", lastModified);
        if (method.equals("HEAD")) {
            exchange.getResponseHeaders().set("Content-Length", Integer.toString(body.length));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
            return;
        }
        started.countDown();
        if (hold != null) {
            try {
                hold.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        int from = range == null ? 0 : Integer.parseInt(range.replaceAll("bytes=|-", ""));
        if (from > 0) {
            exchange.getResponseHeaders().set("Content-Range",
                    "bytes " + from + "-" + (body.length - 1) + "/" + body.length);
        }
        exchange.sendResponseHeaders(from > 0 ? 206 : 200, body.length - from);
        try (OutputStream out = exchange.getResponseBody()) {
            int count = cutAfter < 0 ? body.length - from : Math.min(cutAfter, body.length - from);
            out.write(body, from, count);
            out.flush();
        } catch (IOException e) {
            // Closing a response short of its length is the point of cutAfter.
        }
    }

    private Updater.Outcome update(boolean ifDue) throws IOException {
        settings.clock = Clock.fixed(now, ZoneOffset.UTC);
        return new Updater(new DataDir(dir), settings, said::add).run(ifDue, null);
    }

    private UpdateState state() {
        return UpdateState.read(dir.resolve("state.properties"));
    }

    private boolean answers() {
        return Sample.door(dir, "ZZ9AAA\n", false).contains("Ada Example");
    }

    @Test
    void downloadsLoadsAndThenSkipsAnUnchangedFile() throws IOException {
        assertEquals(Updater.Outcome.UPDATED, update(false));
        assertTrue(answers());
        assertFalse(Files.exists(dir.resolve("l_amat.zip")));
        requests.clear();
        assertEquals(Updater.Outcome.UNCHANGED, update(false));
        assertEquals(List.of("HEAD"), requests);
        lastModified = "Sun, 03 Jan 2027 14:00:00 GMT";
        requests.clear();
        assertEquals(Updater.Outcome.UPDATED, update(false));
        assertEquals(List.of("HEAD", "GET"), requests);
    }

    @Test
    void notDueThenDue() throws IOException {
        assertEquals(Updater.Outcome.UPDATED, update(true), "no database is always due");
        requests.clear();
        now = Instant.parse("2027-01-02T23:00:00Z");
        assertEquals(Updater.Outcome.NOT_DUE, update(true));
        assertTrue(requests.isEmpty());
        now = Instant.parse("2027-01-03T01:00:00Z");
        assertEquals(Updater.Outcome.UNCHANGED, update(true), "a week old: ask");
        now = now.plus(Duration.ofHours(1));
        assertEquals(Updater.Outcome.NOT_DUE, update(true), "asked recently");
        now = now.plus(Duration.ofHours(20));
        assertEquals(Updater.Outcome.UNCHANGED, update(true));
    }

    @Test
    void serverErrorKeepsOldDataAndWaitsLongerEachTime() throws IOException {
        Sample.basic().install(dir);
        status = 503;
        now = Instant.parse("2027-02-01T00:00:00Z");
        long[] hours = {1, 2, 4, 8, 16, 24, 24};
        for (int i = 0; i < hours.length; i++) {
            assertEquals(Updater.Outcome.FAILED, update(true));
            assertEquals(now.plus(Duration.ofHours(hours[i])), state().nextRetry, "failure " + (i + 1));
            now = now.plus(Duration.ofHours(hours[i])).minusSeconds(1);
            assertEquals(Updater.Outcome.NOT_DUE, update(true));
            now = now.plusSeconds(1);
        }
        assertTrue(answers());
        assertTrue(Files.readString(dir.resolve("update.log")).contains("503"));
        status = 200;
        assertEquals(Updater.Outcome.UPDATED, update(true));
        assertEquals(0, state().failures);
        assertEquals(Duration.ofSeconds(4500), UpdateState.backoff(1, 1.0));
    }

    @Test
    void offline() throws IOException {
        Sample.basic().install(dir);
        server.stop(0);
        assertEquals(Updater.Outcome.FAILED, update(false));
        assertEquals(1, state().failures);
        assertTrue(answers());
    }

    @Test
    void interruptedDownloadResumesInTheSameRun() throws IOException {
        cutAfter = body.length / 2 + 1;
        assertEquals(Updater.Outcome.UPDATED, update(false));
        assertTrue(requests.contains("GET bytes=" + cutAfter + "-"), requests.toString());
        assertTrue(answers());
    }

    @Test
    void interruptedDownloadResumesInALaterRun() throws IOException {
        cutAfter = 10;
        assertEquals(Updater.Outcome.FAILED, update(false));
        assertEquals(50, Files.size(dir.resolve("l_amat.zip.part")), "five attempts of ten bytes");
        cutAfter = -1;
        requests.clear();
        assertEquals(Updater.Outcome.UPDATED, update(false));
        assertEquals(List.of("HEAD", "GET bytes=50-"), requests);
    }

    @Test
    void partOfAnOlderReleaseIsNotContinued() throws IOException {
        cutAfter = 10;
        update(false);
        cutAfter = -1;
        lastModified = "Sun, 03 Jan 2027 14:00:00 GMT";
        requests.clear();
        assertEquals(Updater.Outcome.UPDATED, update(false));
        assertEquals(List.of("HEAD", "GET"), requests);
    }

    @Test
    void badFileFromTheServerIsThrownAway() throws IOException {
        Sample.basic().install(dir);
        body = "<html>error page</html>".getBytes();
        assertEquals(Updater.Outcome.FAILED, update(false));
        assertFalse(Files.exists(dir.resolve("l_amat.zip")));
        assertTrue(answers());
    }

    @Test
    void twoUpdatesAtOnce() throws Exception {
        hold = new CountDownLatch(1);
        var first = Executors.newSingleThreadExecutor();
        var running = first.submit(() -> update(false));
        assertTrue(started.await(10, TimeUnit.SECONDS));
        assertEquals(Updater.Outcome.BUSY,
                new Updater(new DataDir(dir), settings, said::add).run(false, null));
        hold.countDown();
        assertEquals(Updater.Outcome.UPDATED, running.get(30, TimeUnit.SECONDS));
        first.shutdown();
    }

    @Test
    void fullDisk() throws IOException {
        Sample.basic().install(dir);
        settings.space = path -> 100;
        assertEquals(Updater.Outcome.FAILED, update(false));
        assertEquals(List.of("HEAD"), requests, "nothing downloaded");
        assertTrue(said.toString().contains("Not enough disk space"), said.toString());
        assertTrue(answers());
    }

    @Test
    void stateRules() {
        UpdateState state = new UpdateState();
        LocalDate date = LocalDate.of(2026, 12, 27);
        assertTrue(state.due(now, null));
        assertFalse(state.due(now, date));
        assertTrue(state.due(now.plus(Duration.ofDays(5)), date));
    }
}
