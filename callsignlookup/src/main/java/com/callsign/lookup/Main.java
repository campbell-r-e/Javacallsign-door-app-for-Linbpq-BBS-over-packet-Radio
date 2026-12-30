package com.callsign.lookup;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;

/** The command line. */
public final class Main {
    /** Exit codes; documented in the README, so keep them stable. */
    static final int OK = 0;
    static final int NO_MATCH = 1;
    static final int USAGE = 2;
    static final int NO_DATA = 3;
    static final int UPDATE_FAILED = 4;
    static final int BUSY = 5;
    static final int NOT_SCHEDULED = 6;

    private static final List<String> SEARCHES = List.of("full", "call", "name", "city", "zip", "club", "old");
    private static final String USAGE_TEXT = String.join("\n",
            "usage: java -jar callsign-lookup.jar [--data DIR] COMMAND",
            "  lookup CALL | lookup name SMITH, JOHN | lookup city NEWINGTON, CT ...",
            "  full CALL, name ..., city ..., zip ..., club ..., old CALL   (add --all",
            "      to include expired and canceled licenses)",
            "  door [--callsign-first] [--idle SECONDS]",
            "      --width N sets the line width of searches and the door (40-132, 78)",
            "  update [--if-due] [--file ZIP] [--keep-zip] [--url URL] [--min-licenses N]",
            "  install-schedule [--remove] [--yes] [--method systemd|cron|launchd]",
            "  version, help",
            "The data directory is --data, else $CALLSIGN_DATA, else ~/.callsign-lookup.");

    private Main() {}

    public static void main(String[] args) {
        PrintStream out = new PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.out), true,
                StandardCharsets.US_ASCII);
        System.exit(run(args, out));
    }

    static int run(String[] args, PrintStream out) {
        try {
            return new Arguments(args).execute(out);
        } catch (IllegalArgumentException e) {
            out.println(Text.ascii(e.getMessage()));
            out.println(USAGE_TEXT);
            return USAGE;
        } catch (IOException e) {
            out.println("Error: " + Text.ascii(e.toString()));
            return UPDATE_FAILED;
        }
    }

    /** Options may stand anywhere; the first other word is the command. */
    private static final class Arguments {
        private final List<String> words = new ArrayList<>();
        private final Updater.Settings settings = new Updater.Settings();
        private String data = System.getenv("CALLSIGN_DATA");
        private String file;
        private String method;
        private boolean all;
        private boolean ifDue;
        private boolean callsignFirst;
        private boolean remove;
        private boolean yes;
        private int idleSeconds = 300;
        private int width = Text.WIDTH;

        Arguments(String[] args) {
            for (int i = 0; i < args.length; i++) {
                switch (args[i]) {
                    case "--data" -> data = value(args, ++i);
                    case "--file" -> file = value(args, ++i);
                    case "--url" -> settings.url = URI.create(value(args, ++i));
                    case "--min-licenses" -> settings.minLicenses = Long.parseLong(value(args, ++i));
                    case "--method" -> method = value(args, ++i);
                    case "--idle" -> idleSeconds = Integer.parseInt(value(args, ++i));
                    case "--width" -> width = width(value(args, ++i));
                    case "--keep-zip" -> settings.keepZip = true;
                    case "--all" -> all = true;
                    case "--if-due" -> ifDue = true;
                    case "--callsign-first" -> callsignFirst = true;
                    case "--remove" -> remove = true;
                    case "--yes" -> yes = true;
                    default -> {
                        if (args[i].startsWith("--")) {
                            throw new IllegalArgumentException("Unknown option " + args[i]);
                        }
                        words.add(args[i]);
                    }
                }
            }
        }

        private static String value(String[] args, int i) {
            if (i >= args.length) {
                throw new IllegalArgumentException(args[i - 1] + " needs a value");
            }
            return args[i];
        }

        private static int width(String value) {
            int width = value.matches("\\d{1,3}") ? Integer.parseInt(value) : 0;
            if (width < Text.MIN_WIDTH || width > Text.MAX_WIDTH) {
                throw new IllegalArgumentException(
                        "--width must be from " + Text.MIN_WIDTH + " to " + Text.MAX_WIDTH);
            }
            return width;
        }

        private DataDir dir() {
            return new DataDir(data != null && !data.isEmpty()
                    ? Path.of(data)
                    : Path.of(System.getProperty("user.home"), ".callsign-lookup"));
        }

        int execute(PrintStream out) throws IOException {
            if (words.isEmpty()) {
                throw new IllegalArgumentException("No command given");
            }
            String command = words.get(0).toLowerCase(Locale.ROOT);
            String rest = String.join(" ", words.subList(1, words.size()));
            if (command.equals("lookup")) {
                return lookup(rest, out);
            }
            if (SEARCHES.contains(command)) {
                return lookup(command + " " + rest, out);
            }
            return switch (command) {
                case "door" -> door(out);
                case "update" -> update(out);
                case "install-schedule" -> schedule(out);
                case "version" -> {
                    String version = Main.class.getPackage().getImplementationVersion();
                    out.println("callsign-lookup " + (version == null ? "(unpackaged)" : version));
                    yield OK;
                }
                case "help" -> {
                    out.println(USAGE_TEXT);
                    yield OK;
                }
                default -> throw new IllegalArgumentException("Unknown command " + command);
            };
        }

        private Commands commands() {
            return new Commands(dir(), Clock.systemDefaultZone(), 20, width);
        }

        private int lookup(String query, PrintStream out) {
            if (query.isBlank()) {
                throw new IllegalArgumentException("Nothing to look up");
            }
            Commands commands = commands();
            String age = commands.dataAge();
            Commands.Reply reply = commands.answer(all ? "ALL " + query : query);
            if (age != null) {
                Text.wrap(age, width).forEach(out::println);
            }
            reply.header().forEach(out::println);
            reply.lines().forEach(out::println);
            return age == null ? NO_DATA : reply.found() ? OK : NO_MATCH;
        }

        private int door(PrintStream out) {
            new Door(commands(), new LineInput(System.in, idleSeconds * 1000L), out).run(callsignFirst);
            return OK;
        }

        private int update(PrintStream out) throws IOException {
            Updater updater = new Updater(dir(), settings, out::println);
            Updater.Outcome outcome = updater.run(ifDue, file == null ? null : Path.of(file));
            return switch (outcome) {
                case FAILED -> UPDATE_FAILED;
                case BUSY -> ifDue ? OK : BUSY;
                default -> OK;
            };
        }

        private int schedule(PrintStream out) throws IOException {
            Path jar;
            try {
                jar = Path.of(Main.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            } catch (URISyntaxException e) {
                throw new IOException(e);
            }
            if (!remove && !Files.isRegularFile(jar)) {
                throw new IllegalArgumentException("install-schedule must be run from the jar");
            }
            Scheduler scheduler = new Scheduler(Path.of(System.getProperty("user.home")),
                    Path.of(System.getProperty("java.home"), "bin", "java"), jar, dir().root(),
                    Scheduler.processes(), out, ThreadLocalRandom.current().nextInt(60));
            if (remove) {
                scheduler.remove();
                return OK;
            }
            Scheduler.Method chosen = method == null
                    ? scheduler.detect(System.getProperty("os.name"))
                    : Scheduler.Method.valueOf(method.toUpperCase(Locale.ROOT));
            BufferedReader answers = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            try {
                return scheduler.install(chosen, yes, answers) ? OK : NOT_SCHEDULED;
            } catch (IOException e) {
                out.println(Text.ascii(e.getMessage()));
                out.println("Nothing was scheduled. To do it by hand, add this to your crontab:");
                out.println(scheduler.cronLine());
                return NOT_SCHEDULED;
            }
        }
    }
}
