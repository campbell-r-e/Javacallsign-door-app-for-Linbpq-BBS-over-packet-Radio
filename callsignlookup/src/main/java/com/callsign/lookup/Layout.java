package com.callsign.lookup;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The ULS tables, their fields in file order, and a plain label for each. */
final class Layout {
    record Field(String name, boolean integer, boolean freeText, String label, String codeSet) {}

    record Table(String code, String title, List<Field> fields) {}

    private static final Map<String, Table> TABLES = read();

    private Layout() {}

    static Map<String, Table> tables() {
        return TABLES;
    }

    private static Map<String, Table> read() {
        Map<String, Table> tables = new LinkedHashMap<>();
        List<Field> fields = null;
        for (String line : Resources.lines("/uls/layout.txt")) {
            if (line.startsWith("[")) {
                String code = line.substring(1, 3);
                fields = new ArrayList<>();
                tables.put(code, new Table(code, line.substring(5), Collections.unmodifiableList(fields)));
            } else {
                int eq = line.indexOf('=');
                String name = line.substring(0, eq);
                String[] label = line.substring(eq + 1).split("\\|", 2);
                fields.add(new Field(name.replace("#", "").replace("*", ""), name.endsWith("#"),
                        name.endsWith("*"), label[0], label.length > 1 ? label[1] : null));
            }
        }
        return Collections.unmodifiableMap(tables);
    }
}
