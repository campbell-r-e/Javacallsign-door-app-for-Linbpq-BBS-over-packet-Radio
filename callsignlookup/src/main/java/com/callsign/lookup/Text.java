package com.callsign.lookup;

import java.text.Normalizer;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Plain ASCII lines no wider than a packet terminal. */
final class Text {
    static final int WIDTH = 78;
    private static final int STALE_DAYS = 30;

    private Text() {}

    /** Accents are dropped, other non-ASCII becomes "?", control characters never come through. */
    static String ascii(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(value.length());
        Normalizer.normalize(value, Normalizer.Form.NFD).codePoints().forEach(c -> {
            if (Character.isWhitespace(c)) {
                out.append(' ');
            } else if (c > 32 && c < 127) {
                out.append((char) c);
            } else if (c >= 160 && Character.getType(c) != Character.NON_SPACING_MARK
                    && Character.getType(c) != Character.FORMAT) {
                out.append('?');
            }
        });
        return out.toString().strip();
    }

    /** Breaks at spaces into lines of at most {@link #WIDTH}; continuation lines are indented. */
    static List<String> wrap(String text) {
        List<String> lines = new ArrayList<>();
        String rest = text;
        String indent = "";
        while (indent.length() + rest.length() > WIDTH) {
            int room = WIDTH - indent.length();
            int cut = rest.lastIndexOf(' ', room);
            if (cut <= 0) {
                cut = room;
            }
            lines.add(indent + rest.substring(0, cut).stripTrailing());
            rest = rest.substring(cut).stripLeading();
            indent = "  ";
        }
        lines.add(indent + rest);
        return lines;
    }

    static String dataAge(LocalDate fccDate, LocalDate today) {
        String line = "FCC data of " + DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US).format(fccDate);
        return ChronoUnit.DAYS.between(fccDate, today) > STALE_DAYS
                ? line + " (over " + STALE_DAYS + " days old)" : line;
    }
}
