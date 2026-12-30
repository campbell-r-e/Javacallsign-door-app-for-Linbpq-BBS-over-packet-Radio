package com.callsign.lookup;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Sets up, for the current user, an hourly run of {@code update --if-due}. The run does nothing unless
 * the data is a week old or a retry is due, so a machine that was off catches up within the hour.
 */
final class Scheduler {
    enum Method { SYSTEMD, CRON, LAUNCHD, NONE }

    record Result(int status, String output) {}

    interface CommandRunner {
        Result run(List<String> command, String input) throws IOException;
    }

    static final String MARKER = "# callsign-lookup update";
    private static final String UNIT = "callsign-lookup-update";
    private static final String AGENT = "callsign-lookup.update";
    private static final Pattern NO_CRONTAB = Pattern.compile("no crontab|No such file");

    private final Path home;
    private final Path java;
    private final Path jar;
    private final Path data;
    private final CommandRunner runner;
    private final PrintStream out;
    private final int minute;

    Scheduler(Path home, Path java, Path jar, Path data, CommandRunner runner, PrintStream out, int minute) {
        this.home = home;
        this.java = java.toAbsolutePath();
        this.jar = jar.toAbsolutePath();
        this.data = data.toAbsolutePath();
        this.runner = runner;
        this.out = out;
        this.minute = minute;
    }

    static CommandRunner processes() {
        return (command, input) -> {
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            try (var in = process.getOutputStream()) {
                in.write(input.getBytes(StandardCharsets.UTF_8));
            }
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            try {
                if (!process.waitFor(30, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    return new Result(-1, "timed out");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new Result(-1, "interrupted");
            }
            return new Result(process.exitValue(), output);
        };
    }

    Method detect(String osName) {
        if (osName.toLowerCase(Locale.ROOT).startsWith("mac")) {
            return Method.LAUNCHD;
        }
        if (succeeds("systemctl", "--user", "show-environment")) {
            return Method.SYSTEMD;
        }
        return currentCrontab() != null ? Method.CRON : Method.NONE;
    }

    /** Returns true if the schedule is now installed. */
    boolean install(Method method, boolean assumeYes, BufferedReader answers) throws IOException {
        for (Path path : List.of(java, jar, data)) {
            if (path.toString().chars().anyMatch(Character::isISOControl)) {
                throw new IOException("A path holds a control character; cannot schedule it");
            }
        }
        switch (method) {
            case CRON -> {
                String current = currentCrontab();
                if (current == null) {
                    return byHand();
                }
                out.println("This line will be added to your crontab:");
                out.println(cronLine());
                if (!confirmed(assumeYes, answers)) {
                    return false;
                }
                require(runner.run(List.of("crontab", "-"), withoutOurs(current) + cronLine() + "\n"));
                out.println("Added. The cron service must be running for it to work.");
            }
            case SYSTEMD -> {
                out.println("These two files will be written, and the timer enabled:");
                out.println("--- " + unit(".service"));
                out.print(service());
                out.println("--- " + unit(".timer"));
                out.print(timer());
                if (!confirmed(assumeYes, answers)) {
                    return false;
                }
                Files.createDirectories(unit(".timer").getParent());
                Files.writeString(unit(".service"), service());
                Files.writeString(unit(".timer"), timer());
                try {
                    require(runner.run(List.of("systemctl", "--user", "daemon-reload"), ""));
                    require(runner.run(List.of("systemctl", "--user", "enable", "--now", UNIT + ".timer"), ""));
                } catch (IOException e) {
                    // Leave nothing half installed behind.
                    Files.delete(unit(".timer"));
                    Files.delete(unit(".service"));
                    throw e;
                }
                out.println("Added. To have it run while you are logged out: loginctl enable-linger");
            }
            case LAUNCHD -> {
                out.println("This file will be written and loaded:");
                out.println("--- " + agent());
                out.print(plist());
                if (!confirmed(assumeYes, answers)) {
                    return false;
                }
                Files.createDirectories(agent().getParent());
                Files.writeString(agent(), plist());
                runner.run(List.of("launchctl", "unload", agent().toString()), "");
                try {
                    require(runner.run(List.of("launchctl", "load", "-w", agent().toString()), ""));
                } catch (IOException e) {
                    Files.delete(agent());
                    throw e;
                }
                out.println("Added.");
            }
            default -> {
                return byHand();
            }
        }
        return true;
    }

    /** Takes out whatever {@link #install} put in, by any method. */
    void remove() throws IOException {
        boolean found = false;
        if (Files.exists(unit(".timer"))) {
            succeeds("systemctl", "--user", "disable", "--now", UNIT + ".timer");
            Files.delete(unit(".timer"));
            Files.deleteIfExists(unit(".service"));
            succeeds("systemctl", "--user", "daemon-reload");
            out.println("Removed the systemd user timer.");
            found = true;
        }
        if (Files.exists(agent())) {
            succeeds("launchctl", "unload", "-w", agent().toString());
            Files.delete(agent());
            out.println("Removed the launchd agent.");
            found = true;
        }
        String current = currentCrontab();
        if (current != null && current.contains(MARKER)) {
            require(runner.run(List.of("crontab", "-"), withoutOurs(current)));
            out.println("Removed the crontab line.");
            found = true;
        }
        if (!found) {
            out.println("Nothing was scheduled by this program.");
        }
    }

    private boolean byHand() {
        out.println("Cannot set up a schedule on this system. Add this line by hand, for example to the");
        out.println("crontab of the account that owns the data:");
        out.println(cronLine());
        return false;
    }

    private boolean confirmed(boolean assumeYes, BufferedReader answers) throws IOException {
        if (assumeYes) {
            return true;
        }
        out.print("Add this? [y/N] ");
        out.flush();
        String answer = answers.readLine();
        boolean yes = answer != null && answer.strip().toLowerCase(Locale.ROOT).startsWith("y");
        if (!yes) {
            out.println("Nothing added.");
        }
        return yes;
    }

    private static void require(Result result) throws IOException {
        if (result.status() != 0) {
            throw new IOException("The scheduler refused: " + result.output().strip());
        }
    }

    private boolean succeeds(String... command) {
        try {
            return runner.run(List.of(command), "").status() == 0;
        } catch (IOException e) {
            return false;
        }
    }

    /** The user's crontab, "" if there is none yet, or null if it cannot be read safely. */
    private String currentCrontab() {
        try {
            Result result = runner.run(List.of("crontab", "-l"), "");
            if (result.status() == 0) {
                return result.output();
            }
            // Writing over a crontab we failed to read would destroy the user's other jobs.
            return NO_CRONTAB.matcher(result.output()).find() ? "" : null;
        } catch (IOException e) {
            return null;
        }
    }

    private static String withoutOurs(String crontab) {
        List<String> kept = new ArrayList<>(crontab.lines().filter(l -> !l.endsWith(MARKER)).toList());
        return kept.isEmpty() ? "" : String.join("\n", kept) + "\n";
    }

    String cronLine() {
        return minute + " * * * * " + shell(java) + " -Xmx256m -jar " + shell(jar) + " --data " + shell(data)
                + " update --if-due >/dev/null 2>&1 " + MARKER;
    }

    private static String shell(Path path) {
        // cron treats an unescaped % as a line break.
        return "'" + path.toString().replace("'", "'\\''").replace("%", "\\%") + "'";
    }

    private Path unit(String suffix) {
        return home.resolve(".config/systemd/user").resolve(UNIT + suffix);
    }

    private Path agent() {
        return home.resolve("Library/LaunchAgents").resolve(AGENT + ".plist");
    }

    private static String quoted(Path path) {
        return "\"" + path.toString().replace("\\", "\\\\").replace("\"", "\\\"").replace("%", "%%")
                .replace("$", "$$") + "\"";
    }

    private String service() {
        return "[Unit]\nDescription=Update the offline FCC call sign data\n\n[Service]\nType=oneshot\n"
                + "ExecStart=" + quoted(java) + " -Xmx256m -jar " + quoted(jar) + " --data " + quoted(data)
                + " update --if-due\n";
    }

    private String timer() {
        return "[Unit]\nDescription=Check for new FCC call sign data\n\n[Timer]\nOnCalendar=*:"
                + String.format(Locale.ROOT, "%02d", minute)
                + "\nPersistent=true\n\n[Install]\nWantedBy=timers.target\n";
    }

    private String plist() {
        StringBuilder arguments = new StringBuilder();
        for (String argument : List.of(java.toString(), "-Xmx256m", "-jar", jar.toString(), "--data",
                data.toString(), "update", "--if-due")) {
            arguments.append("        <string>")
                    .append(argument.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;"))
                    .append("</string>\n");
        }
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<plist version=\"1.0\">\n<dict>\n    <key>Label</key><string>" + AGENT + "</string>\n"
                + "    <key>ProgramArguments</key>\n    <array>\n" + arguments + "    </array>\n"
                + "    <key>StartInterval</key><integer>3600</integer>\n"
                + "    <key>RunAtLoad</key><true/>\n</dict>\n</plist>\n";
    }
}
