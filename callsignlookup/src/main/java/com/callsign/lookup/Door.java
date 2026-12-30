package com.callsign.lookup;

import java.io.PrintStream;
import java.util.List;
import java.util.Locale;

/** The conversation with a caller on standard input and output. */
final class Door {
    private static final String PROMPT = "Call sign or command (H help, B bye):";

    private final Commands commands;
    private final LineInput input;
    private final PrintStream out;
    private List<String> pending = List.of();
    private int pageSize;

    Door(Commands commands, LineInput input, PrintStream out) {
        this.commands = commands;
        this.input = input;
        this.out = out;
    }

    /** With {@code callsignFirst} the first line is the caller's call sign, as LinBPQ sends it. */
    void run(boolean callsignFirst) {
        if (callsignFirst) {
            String caller = input.next();
            if (caller == null) {
                return;
            }
            say("Hello " + caller.replaceAll("[^A-Za-z0-9/-]", "").toUpperCase(Locale.ROOT));
        }
        say("FCC amateur license lookup");
        String age = commands.dataAge();
        if (age != null) {
            say(age);
        }
        say(PROMPT);
        // Output errors mean the caller has gone.
        for (String line = input.next(); line != null && !out.checkError(); line = input.next()) {
            String word = line.strip().toUpperCase(Locale.ROOT);
            if (word.equals("B") || word.equals("Q") || word.equals("BYE")) {
                say("73");
                return;
            }
            if (word.equals("M") || word.equals("MORE")) {
                if (pending.isEmpty()) {
                    say("Nothing more.");
                } else {
                    page();
                }
            } else if (!word.isEmpty()) {
                Commands.Reply reply = commands.answer(line);
                pending = reply.lines();
                pageSize = reply.pageSize();
                reply.header().forEach(this::say);
                page();
            }
            say(PROMPT);
        }
        if (input.timedOut()) {
            say("No input for a while. 73");
        }
    }

    private void page() {
        int shown = Math.min(pageSize, pending.size());
        pending.subList(0, shown).forEach(this::say);
        pending = pending.subList(shown, pending.size());
        if (!pending.isEmpty()) {
            say(pending.size() + " more lines. M for more.");
        }
    }

    private void say(String line) {
        out.print(line);
        out.print('\n');
        out.flush();
    }
}
