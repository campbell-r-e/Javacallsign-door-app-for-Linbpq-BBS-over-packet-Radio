package com.callsign.lookup;

import java.util.HashMap;
import java.util.Map;

/** Turns FCC codes into the words of the FCC's own definitions. */
final class Codes {
    private static final Map<String, String> WORDS = read();

    private Codes() {}

    /** The meaning of a code, or the code itself when the FCC defines none. */
    static String decode(String codeSet, String code) {
        if (codeSet == null) {
            return code;
        }
        if (codeSet.equals("yn")) {
            return code.equals("Y") ? "Yes" : code.equals("N") ? "No" : code;
        }
        return WORDS.getOrDefault(codeSet + "\t" + code, code);
    }

    private static Map<String, String> read() {
        Map<String, String> words = new HashMap<>();
        for (String line : Resources.lines("/uls/codes.tsv")) {
            String[] parts = line.split("\t", 3);
            words.put(parts[0] + "\t" + parts[1], parts[2]);
        }
        return words;
    }
}
