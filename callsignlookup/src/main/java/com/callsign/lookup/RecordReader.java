package com.callsign.lookup;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.StandardCharsets;

/**
 * Reads a ULS .dat file one record at a time. A record starts with its table code and a pipe; a line
 * that does not is the rest of a record that was broken by a line break inside a field.
 */
final class RecordReader {
    /** Longer records are damage, not data; this also bounds memory use. */
    static final int MAX_RECORD = 65536;
    private static final Charset FALLBACK = Charset.forName("windows-1252");

    private final InputStream in;
    private final String start;
    private final byte[] buffer = new byte[65536];
    private final CharsetDecoder utf8 = StandardCharsets.UTF_8.newDecoder();
    private int position;
    private int limit;
    private String lookahead;
    private long newlines;
    private long joined;
    private long discarded;

    /** A null code means every line is a record of its own. */
    RecordReader(InputStream in, String tableCode) {
        this.in = in;
        this.start = tableCode == null ? null : tableCode + "|";
    }

    /** The next whole record, or null at the end of the file. */
    String next() throws IOException {
        String line = lookahead != null ? lookahead : readLine();
        lookahead = null;
        while (line != null && !startsRecord(line)) {
            if (!line.isBlank()) {
                discarded++;
            }
            line = readLine();
        }
        if (line == null || start == null) {
            return line;
        }
        StringBuilder record = new StringBuilder(line);
        String more;
        while ((more = readLine()) != null && !startsRecord(more)) {
            if (record.length() + more.length() >= MAX_RECORD) {
                discarded++;
            } else {
                record.append('\n').append(more);
            }
        }
        lookahead = more;
        int end = record.length();
        while (end > 0 && record.charAt(end - 1) == '\n') {
            end--;
        }
        record.setLength(end);
        if (record.indexOf("\n") >= 0) {
            joined++;
        }
        return record.toString();
    }

    private boolean startsRecord(String line) {
        return start == null ? !line.isEmpty() : line.startsWith(start);
    }

    private String readLine() throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream(256);
        boolean any = false;
        while (true) {
            if (position == limit) {
                limit = Math.max(in.read(buffer), 0);
                position = 0;
                if (limit == 0) {
                    return any ? decode(line.toByteArray()) : null;
                }
            }
            int from = position;
            while (position < limit && buffer[position] != '\n') {
                position++;
            }
            any = true;
            line.write(buffer, from, Math.min(position - from, Math.max(MAX_RECORD - line.size(), 0)));
            if (position < limit) {
                position++;
                newlines++;
                return decode(line.toByteArray());
            }
        }
    }

    private String decode(byte[] bytes) {
        int length = bytes.length;
        while (length > 0 && bytes[length - 1] == '\r') {
            length--;
        }
        String text;
        try {
            text = utf8.decode(ByteBuffer.wrap(bytes, 0, length)).toString();
        } catch (CharacterCodingException e) {
            text = new String(bytes, 0, length, FALLBACK);
        }
        return text.indexOf('\0') < 0 ? text : text.replace("\0", "");
    }

    /** Line breaks seen so far, the figure the FCC's counts file gives (wc -l). */
    long newlines() {
        return newlines;
    }

    long joined() {
        return joined;
    }

    /** Lines that belonged to no record, or overflowed one. */
    long discarded() {
        return discarded;
    }
}
