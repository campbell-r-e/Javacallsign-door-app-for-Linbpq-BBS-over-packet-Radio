package com.callsign.lookup;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Turns results into the lines a caller reads. */
final class Formatter {
    private Formatter() {}

    /**
     * One match: call sign, name, class, city, state, status. At the default width or wider it is one
     * line and a long name is shortened. Narrower, what does not fit goes on indented lines, so that
     * nothing is lost. The lines are joined with newlines, to be paged as one entry.
     */
    static String entry(Match m, int width) {
        StringBuilder tail = new StringBuilder();
        append(tail, Codes.decode("class", Text.ascii(m.operatorClass())));
        append(tail, (Text.ascii(m.city()) + " " + Text.ascii(m.state())).strip());
        append(tail, Codes.decode("license", Text.ascii(m.status())));
        String head = Text.ascii(m.call()) + "  ";
        String name = Text.ascii(m.name());
        String whole = head + name + tail;
        if (whole.length() <= width) {
            return whole;
        }
        if (width >= Text.WIDTH) {
            String line = head + name.substring(0, Math.max(width - head.length() - tail.length(), 0))
                    .stripTrailing() + tail;
            return line.length() > width ? line.substring(0, width) : line;
        }
        List<String> lines = new ArrayList<>(Text.wrap(head + name, width));
        if (tail.length() > 0) {
            lines.addAll(Text.wrap(tail.substring(2), width, "  "));
        }
        return String.join("\n", lines);
    }

    private static void append(StringBuilder to, String part) {
        if (!part.isEmpty()) {
            to.append(", ").append(part);
        }
    }

    /** The main record of one license, with the full mailing address. */
    static List<String> record(Search search, Match m, int width) throws SQLException {
        Map<String, String> hd = first(search, "HD", m.id());
        Map<String, String> en = licensee(search, m.id());
        Map<String, String> am = first(search, "AM", m.id());
        List<String> lines = new ArrayList<>();
        add(lines, width, "", Text.ascii(m.call()) + "  " + Codes.decode("license", Text.ascii(m.status())));
        add(lines, width, "", m.name());
        add(lines, width, "Attn: ", en.get("attention_line"));
        add(lines, width, "", en.get("street_address"));
        add(lines, width, "PO Box ", en.get("po_box"));
        String place = (orEmpty(en.get("city")) + " " + orEmpty(en.get("state")) + " "
                + zip(en.get("zip_code"))).strip();
        add(lines, width, "", place);
        add(lines, width, "Phone: ", en.get("phone"));
        add(lines, width, "Email: ", en.get("email"));
        add(lines, width, "FRN: ", en.get("frn"));
        add(lines, width, "Class: ", Codes.decode("class", orEmpty(am.get("operator_class"))));
        add(lines, width, "Granted: ", hd.get("grant_date"));
        add(lines, width, "Expires: ", hd.get("expired_date"));
        add(lines, width, "Canceled: ", hd.get("cancellation_date"));
        add(lines, width, "Previous call: ", am.get("previous_callsign"));
        add(lines, width, "Trustee: ", (orEmpty(am.get("trustee_callsign")) + " "
                + orEmpty(am.get("trustee_name"))).strip());
        return lines;
    }

    /** Every non-empty field of every table for one license. */
    static List<String> full(Search search, Match m, int width) throws SQLException {
        List<String> lines = new ArrayList<>();
        add(lines, width, "", "All FCC fields for " + Text.ascii(m.call()) + ", "
                + Codes.decode("license", Text.ascii(m.status())));
        for (Layout.Table table : Layout.tables().values()) {
            List<Map<String, String>> rows = search.rows(table, m.id());
            for (int i = 0; i < rows.size(); i++) {
                add(lines, width, "", "-- " + table.title()
                        + (rows.size() > 1 ? " " + (i + 1) + " of " + rows.size() : "") + " --");
                for (Layout.Field field : table.fields()) {
                    String value = rows.get(i).get(field.name());
                    if (value != null) {
                        add(lines, width, field.label() + ": ", Codes.decode(field.codeSet(), value));
                    }
                }
            }
        }
        return lines;
    }

    private static Map<String, String> first(Search search, String table, long id) throws SQLException {
        List<Map<String, String>> rows = search.rows(Layout.tables().get(table), id);
        return rows.isEmpty() ? Map.of() : rows.get(0);
    }

    private static Map<String, String> licensee(Search search, long id) throws SQLException {
        return search.rows(Layout.tables().get("EN"), id).stream()
                .filter(row -> "L".equals(row.get("entity_type")))
                .findFirst()
                .orElse(Map.of());
    }

    private static void add(List<String> lines, int width, String label, String value) {
        String text = Text.ascii(value);
        if (!text.isEmpty()) {
            lines.addAll(Text.wrap(label + text, width));
        }
    }

    private static String zip(String zip) {
        if (zip == null) {
            return "";
        }
        return zip.length() == 9 ? zip.substring(0, 5) + "-" + zip.substring(5) : zip;
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }
}
