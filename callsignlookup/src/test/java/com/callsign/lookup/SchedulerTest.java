package com.callsign.lookup;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Against a pretend crontab and systemctl; nothing is scheduled on the test machine. */
class SchedulerTest {
    @TempDir
    Path home;

    private String crontab = "0 0 * * * other-job\n";
    private int listStatus;
    private int enableStatus;
    private final List<String> commands = new ArrayList<>();
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    private Scheduler scheduler() {
        Scheduler.CommandRunner runner = (command, input) -> {
            commands.add(String.join(" ", command));
            if (command.equals(List.of("crontab", "-l"))) {
                return new Scheduler.Result(listStatus, listStatus == 0 ? crontab : "permission denied");
            }
            if (command.equals(List.of("crontab", "-"))) {
                crontab = input;
            }
            return new Scheduler.Result(command.contains("enable") ? enableStatus : 0, "no user bus");
        };
        return new Scheduler(home, Path.of("/j ava/bin/java"), Path.of("/opt/it's/callsign-lookup.jar"),
                Path.of("/srv/100%"), runner, new PrintStream(out, true), 17);
    }

    private static BufferedReader typed(String answer) {
        return new BufferedReader(new StringReader(answer));
    }

    @Test
    void cronAsksAddsOnceAndRemoves() throws IOException {
        assertFalse(scheduler().install(Scheduler.Method.CRON, false, typed("n\n")));
        assertEquals("0 0 * * * other-job\n", crontab);
        assertTrue(out.toString().contains(scheduler().cronLine()), "shown before asking");
        assertTrue(scheduler().install(Scheduler.Method.CRON, false, typed("y\n")));
        assertTrue(scheduler().install(Scheduler.Method.CRON, true, typed("")));
        assertEquals("0 0 * * * other-job\n17 * * * * '/j ava/bin/java' -Xmx256m -jar "
                + "'/opt/it'\\''s/callsign-lookup.jar' --data '/srv/100\\%' update --if-due >/dev/null 2>&1 "
                + Scheduler.MARKER + "\n", crontab);
        scheduler().remove();
        assertEquals("0 0 * * * other-job\n", crontab);
    }

    @Test
    void anUnreadableCrontabIsNeverOverwritten() throws IOException {
        listStatus = 1;
        assertFalse(scheduler().install(Scheduler.Method.CRON, true, typed("")));
        assertFalse(commands.contains("crontab -"));
        assertTrue(out.toString().contains("Add this line by hand"));
    }

    @Test
    void systemdAndLaunchdWriteAndRemoveTheirFiles() throws IOException {
        assertTrue(scheduler().install(Scheduler.Method.SYSTEMD, true, typed("")));
        Path service = home.resolve(".config/systemd/user/callsign-lookup-update.service");
        assertTrue(Files.readString(service).contains("\"/srv/100%%\" update --if-due"));
        assertTrue(commands.contains("systemctl --user enable --now callsign-lookup-update.timer"));
        assertTrue(scheduler().install(Scheduler.Method.LAUNCHD, true, typed("")));
        Path agent = home.resolve("Library/LaunchAgents/callsign-lookup.update.plist");
        assertTrue(Files.readString(agent).contains("<string>--if-due</string>"));
        scheduler().remove();
        assertFalse(Files.exists(service));
        assertFalse(Files.exists(agent));
    }

    @Test
    void aRefusedTimerLeavesNoFiles() {
        enableStatus = 1;
        org.junit.jupiter.api.Assertions.assertThrows(IOException.class,
                () -> scheduler().install(Scheduler.Method.SYSTEMD, true, typed("")));
        assertFalse(Files.exists(home.resolve(".config/systemd/user/callsign-lookup-update.timer")));
        assertFalse(Files.exists(home.resolve(".config/systemd/user/callsign-lookup-update.service")));
    }

    @Test
    void detects() {
        assertEquals(Scheduler.Method.LAUNCHD, scheduler().detect("Mac OS X"));
        assertEquals(Scheduler.Method.SYSTEMD, scheduler().detect("Linux"));
    }
}
