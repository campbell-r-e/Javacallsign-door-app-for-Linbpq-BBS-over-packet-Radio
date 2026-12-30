package com.callsign.lookup;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.function.Consumer;

/** Fetches the FCC zip, resuming a broken download where it stopped. */
final class Downloader {
    /** What the server says about the file now. */
    record Remote(String lastModified, long length) {
        String key() {
            return lastModified + " " + length;
        }
    }

    private static final String USER_AGENT = "callsign-lookup/1.0";
    private static final int ATTEMPTS = 5;

    private final URI url;
    private final int timeoutMillis;
    private final Consumer<String> log;

    Downloader(URI url, int timeoutMillis, Consumer<String> log) {
        this.url = url;
        this.timeoutMillis = timeoutMillis;
        this.log = log;
    }

    Remote head() throws IOException {
        HttpURLConnection connection = open();
        connection.setRequestMethod("HEAD");
        try {
            requireStatus(connection, 200);
            String lastModified = connection.getHeaderField("Last-Modified");
            long length = connection.getContentLengthLong();
            if (lastModified == null || length <= 0) {
                throw new IOException("The server did not say the date and size of the file");
            }
            return new Remote(lastModified, length);
        } finally {
            connection.disconnect();
        }
    }

    /** Downloads into {@code dir}; a partial file of the same FCC release is continued. */
    Path fetch(Remote remote, DataDir dir) throws IOException {
        Path part = dir.partial();
        if (Files.exists(part) && !(Files.exists(dir.partialInfo())
                && Files.readString(dir.partialInfo()).equals(remote.key()))) {
            Files.delete(part);
        }
        Files.writeString(dir.partialInfo(), remote.key());
        IOException failure = null;
        for (int attempt = 1; attempt <= ATTEMPTS && size(part) != remote.length(); attempt++) {
            try {
                fetchRest(remote, part);
            } catch (IOException e) {
                failure = e;
                log.accept("Download attempt " + attempt + " stopped at " + size(part) + " of "
                        + remote.length() + " bytes: " + e.getMessage());
            }
        }
        if (size(part) != remote.length()) {
            throw new IOException("Download not finished (" + size(part) + " of " + remote.length()
                    + " bytes); it will be continued next time", failure);
        }
        Files.move(part, dir.zip(), StandardCopyOption.REPLACE_EXISTING);
        Files.deleteIfExists(dir.partialInfo());
        return dir.zip();
    }

    private void fetchRest(Remote remote, Path part) throws IOException {
        long have = size(part);
        if (have > remote.length()) {
            Files.delete(part);
            have = 0;
        }
        HttpURLConnection connection = open();
        if (have > 0) {
            connection.setRequestProperty("Range", "bytes=" + have + "-");
            connection.setRequestProperty("If-Range", remote.lastModified());
        }
        try {
            boolean resumed = have > 0 && connection.getResponseCode() == 206;
            if (resumed) {
                String range = connection.getHeaderField("Content-Range");
                if (range == null || !range.startsWith("bytes " + have + "-")) {
                    Files.delete(part);
                    throw new IOException("The server resumed at the wrong place");
                }
            } else {
                requireStatus(connection, 200);
            }
            String lastModified = connection.getHeaderField("Last-Modified");
            if (lastModified != null && !lastModified.equals(remote.lastModified())) {
                Files.deleteIfExists(part);
                throw new IOException("The FCC file changed during the download");
            }
            try (InputStream in = connection.getInputStream();
                    OutputStream out = Files.newOutputStream(part, StandardOpenOption.CREATE,
                            StandardOpenOption.WRITE,
                            resumed ? StandardOpenOption.APPEND : StandardOpenOption.TRUNCATE_EXISTING)) {
                in.transferTo(out);
            }
        } finally {
            connection.disconnect();
        }
    }

    private HttpURLConnection open() throws IOException {
        HttpURLConnection connection = (HttpURLConnection) url.toURL().openConnection();
        connection.setConnectTimeout(timeoutMillis);
        connection.setReadTimeout(timeoutMillis);
        connection.setUseCaches(false);
        connection.setRequestProperty("User-Agent", USER_AGENT);
        // data.fcc.gov answers 403 to "Accept-Encoding: identity", so that header is never sent.
        connection.setRequestProperty("Accept", "*/*");
        return connection;
    }

    private static void requireStatus(HttpURLConnection connection, int status) throws IOException {
        if (connection.getResponseCode() != status) {
            throw new IOException("The server answered " + connection.getResponseCode() + " for "
                    + connection.getURL());
        }
    }

    private static long size(Path file) throws IOException {
        return Files.exists(file) ? Files.size(file) : 0;
    }
}
