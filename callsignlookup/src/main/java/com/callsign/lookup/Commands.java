package com.callsign.lookup;

import java.nio.file.Files;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** Understands one search command and answers it. */
final class Commands {
    /** The answer to a command; a door sends the header, then {@code pageSize} lines at a time. */
    record Reply(List<String> header, List<String> lines, int pageSize, boolean found) {}

    private static final int LIST_PAGE = 5;
    private static final int TEXT_PAGE = 16;
    private static final Pattern CALL = Pattern.compile("[A-Za-z0-9/*?]{1,10}");
    private static final Pattern ZIP = Pattern.compile("\\d{5}(\\d{4})?");
    private static final Pattern STATE = Pattern.compile("[A-Za-z]{2}");

    static final List<String> HELP = List.of(
            "Type a call sign (W1AW), or part of one with * or ? (W1A*).",
            "FULL W1AW            every FCC field for one license",
            "NAME SMITH, JOHN     last name, first name optional, SMI* allowed",
            "CITY NEWINGTON, CT   licensees in a city",
            "ZIP 06111            licensees in a ZIP code",
            "CLUB words           clubs by name; also CLUB 06111, CLUB CT,",
            "                     CLUB NEWINGTON, CT",
            "OLD CALL             who held a former call sign",
            "Put ALL first to include expired and canceled licenses.",
            "M more, H help, B bye.");

    /** The same for terminals too narrow for the lines above; all of it fits in 40 columns. */
    static final List<String> NARROW_HELP = List.of(
            "Type a call sign (W1AW), or part of",
            "one with * or ? (W1A*).",
            "FULL W1AW     every FCC field",
            "NAME SMITH, JOHN    or NAME SMI*",
            "CITY NEWINGTON, CT",
            "ZIP 06111",
            "CLUB words    or CLUB 06111,",
            "    CLUB CT, CLUB NEWINGTON, CT",
            "OLD CALL      who held a former call",
            "ALL first adds expired and canceled.",
            "M more, H help, B bye.");

    private final DataDir dir;
    private final Clock clock;
    private final int querySeconds;
    private final int width;

    Commands(DataDir dir, Clock clock, int querySeconds) {
        this(dir, clock, querySeconds, Text.WIDTH);
    }

    Commands(DataDir dir, Clock clock, int querySeconds, int width) {
        this.width = width;
        this.dir = dir;
        this.clock = clock;
        this.querySeconds = querySeconds;
    }

    int width() {
        return width;
    }

    /** The age of the data in one line, or null when there is none yet. */
    String dataAge() {
        LocalDate date = Search.dataDate(dir.database());
        return date == null ? null : Text.dataAge(date, LocalDate.now(clock));
    }

    Reply answer(String input) {
        String text = input.strip();
        boolean all = false;
        String[] words = split(text);
        if (words[0].equalsIgnoreCase("ALL")) {
            all = true;
            words = split(words[1]);
        }
        String verb = words[0].toUpperCase(Locale.ROOT);
        String rest = words[1];
        if (verb.isEmpty() || verb.equals("H") || verb.equals("HELP") || verb.equals("?")) {
            boolean fits = HELP.stream().allMatch(line -> line.length() <= width);
            return new Reply(List.of(), fits ? HELP : NARROW_HELP, TEXT_PAGE, true);
        }
        if (!Files.exists(dir.database())) {
            return say("No FCC data yet. The sysop must run the update.");
        }
        try (Search search = Search.open(dir.database(), querySeconds)) {
            return switch (verb) {
                case "FULL" -> single(search, rest, all, true);
                case "CALL" -> call(search, rest, all);
                case "NAME" -> name(search, rest, all);
                case "CITY" -> city(search, rest, all);
                case "ZIP" -> zip(search, rest, all);
                case "CLUB" -> club(search, rest, all);
                case "OLD" -> previous(search, rest, all);
                default -> rest.isEmpty() && looksLikeCall(verb)
                        ? call(search, verb, all)
                        : say("Unknown command. Type H for help.");
            };
        } catch (SQLException e) {
            return say(e.getMessage() != null && e.getMessage().contains("INTERRUPT")
                    ? "That search took too long. Please narrow it."
                    : "The database could not be read. Please tell the sysop.");
        }
    }

    private static String[] split(String text) {
        String[] parts = text.split("\\s+", 2);
        return new String[] {parts[0], parts.length > 1 ? parts[1].strip() : ""};
    }

    /** Commands have no digits; call signs and call sign patterns do, or have a wildcard. */
    private static boolean looksLikeCall(String word) {
        return CALL.matcher(word).matches() && word.chars().anyMatch(c -> Character.isDigit(c) || c == '*');
    }

    private Reply say(String line) {
        return new Reply(List.of(), Text.wrap(line, width), TEXT_PAGE, false);
    }

    private static boolean badCall(String call) {
        return !CALL.matcher(call).matches()
                || Search.firstWildcard(call) < Math.min(2, call.length());
    }

    private static final String CALL_HINT = "Give a call sign, with at least two characters before * or ?.";

    private Reply call(Search search, String call, boolean all) throws SQLException {
        if (badCall(call)) {
            return say(CALL_HINT);
        }
        if (Search.firstWildcard(call) == call.length()) {
            return single(search, call, all, false);
        }
        return list(search.byCall(call, all), all);
    }

    /** One license: its main record, or every field. */
    private Reply single(Search search, String call, boolean all, boolean full) throws SQLException {
        if (badCall(call) || Search.firstWildcard(call) != call.length()) {
            return say("Give one whole call sign.");
        }
        Search.Result result = search.byCall(call, all);
        if (result.matches().isEmpty()) {
            return none(all);
        }
        Match match = result.matches().get(0);
        List<String> lines = new ArrayList<>(full ? Formatter.full(search, match, width) : Formatter.record(search, match, width));
        int older = result.matches().size() - 1;
        if (older > 0 && full) {
            for (Match other : result.matches().subList(1, result.matches().size())) {
                lines.add("");
                lines.addAll(Formatter.full(search, other, width));
            }
        } else if (older > 0) {
            lines.addAll(Text.wrap(older + " older record(s): ALL FULL " + Text.ascii(match.call()), width));
        } else if (!full) {
            lines.addAll(Text.wrap("FULL " + Text.ascii(match.call()) + " shows every field.", width));
        }
        return new Reply(List.of(), lines, TEXT_PAGE, true);
    }

    private Reply none(boolean all) {
        return say(all ? "No match." : "No active license matches. Put ALL first for expired or canceled.");
    }

    private Reply list(Search.Result result, boolean all) {
        int count = result.matches().size();
        if (count == 0) {
            return none(all);
        }
        String header = result.truncated()
                ? "Over " + count + " matches; showing " + count + " of them. Narrow the search."
                : count == 1 ? "1 match." : count + " matches.";
        return new Reply(Text.wrap(header, width),
                result.matches().stream().map(m -> Formatter.entry(m, width)).toList(),
                LIST_PAGE, true);
    }

    private Reply name(Search search, String rest, boolean all) throws SQLException {
        String[] parts = rest.contains(",") ? rest.split(",", 2) : rest.split("\\s+", 2);
        String last = parts[0].strip();
        String first = parts.length > 1 ? parts[1].strip() : "";
        if (last.replace("*", "").length() < 2) {
            return say("Type NAME LAST or NAME LAST, FIRST (at least two letters).");
        }
        return list(search.byName(last, first, all), all);
    }

    /** "CITY, ST" or "CITY ST" as {city, state}; null if there is no two letter state at the end. */
    private static String[] place(String rest) {
        int cut = Math.max(rest.lastIndexOf(','), rest.lastIndexOf(' '));
        if (cut < 0) {
            return null;
        }
        String city = rest.substring(0, cut).replace(",", "").strip();
        String state = rest.substring(cut + 1).strip();
        return city.isEmpty() || !STATE.matcher(state).matches() ? null : new String[] {city, state};
    }

    private Reply city(Search search, String rest, boolean all) throws SQLException {
        String[] place = place(rest);
        return place == null
                ? say("Type CITY NAME, ST (for example CITY NEWINGTON, CT).")
                : list(search.byCity(place[0], place[1], all), all);
    }

    private Reply zip(Search search, String rest, boolean all) throws SQLException {
        String zip = rest.replace("-", "");
        return ZIP.matcher(zip).matches()
                ? list(search.byZip(zip, all), all)
                : say("Type ZIP and five digits.");
    }

    private Reply club(Search search, String rest, boolean all) throws SQLException {
        String zip = rest.replace("-", "");
        if (ZIP.matcher(zip).matches()) {
            return list(search.clubsByZip(zip, all), all);
        }
        if (STATE.matcher(rest).matches()) {
            return list(search.clubsByPlace("", rest, all), all);
        }
        if (rest.contains(",")) {
            String[] place = place(rest);
            if (place != null) {
                return list(search.clubsByPlace(place[0], place[1], all), all);
            }
        }
        return rest.length() < 3
                ? say("Type CLUB and part of a name, a ZIP, a state, or CITY, ST.")
                : list(search.clubsByName(String.join(" ", Arrays.asList(rest.split("\\s+"))), all), all);
    }

    private Reply previous(Search search, String rest, boolean all) throws SQLException {
        return CALL.matcher(rest).matches() && Search.firstWildcard(rest) == rest.length()
                ? list(search.byPreviousCall(rest, all), all)
                : say("Type OLD and one former call sign.");
    }
}
