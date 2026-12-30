package com.callsign.lookup;

import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Lines from a caller: CR, LF or CR LF, at most {@link #MAX} characters kept, everything but
 * printable ASCII ignored.
 */
final class LineInput {
    static final int MAX = 120;
    private static final String END = new String("end");

    private final InputStream in;
    private final long idleMillis;
    private final BlockingQueue<String> lines = new ArrayBlockingQueue<>(16);
    private boolean afterReturn;
    private boolean ended;
    private boolean timedOut;

    /** An idle time of 0 means wait forever. */
    LineInput(InputStream in, long idleMillis) {
        this.in = in;
        this.idleMillis = idleMillis;
        Thread reader = new Thread(this::pump, "caller-input");
        reader.setDaemon(true);
        reader.start();
    }

    /** The next line; null at end of input or after the idle time (see {@link #timedOut}). */
    String next() {
        if (ended) {
            return null;
        }
        try {
            String line = idleMillis > 0 ? lines.poll(idleMillis, TimeUnit.MILLISECONDS) : lines.take();
            if (line == null) {
                ended = true;
                timedOut = true;
                return null;
            }
            if (line == END) {
                ended = true;
                return null;
            }
            return line;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    boolean timedOut() {
        return timedOut;
    }

    private void pump() {
        StringBuilder line = new StringBuilder();
        try {
            for (int c = in.read(); c >= 0; c = in.read()) {
                if (c == '\n' && afterReturn) {
                    afterReturn = false;
                    continue;
                }
                afterReturn = c == '\r';
                if (c == '\r' || c == '\n') {
                    lines.put(line.toString());
                    line.setLength(0);
                } else if (c >= 32 && c < 127 && line.length() < MAX) {
                    line.append((char) c);
                }
            }
            if (line.length() > 0) {
                lines.put(line.toString());
            }
        } catch (IOException e) {
            // A dropped link is the same as end of input.
        } catch (InterruptedException e) {
            return;
        }
        try {
            lines.put(END);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
