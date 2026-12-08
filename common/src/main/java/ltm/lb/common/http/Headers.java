package ltm.lb.common.http;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** Ordered, case-insensitive header list. Repeats are preserved in order. Not thread-safe. */
public final class Headers {
    public record Field(String name, String value) {
    }

    private final List<Field> fields = new ArrayList<>();

    public Headers() {
    }

    public Headers(Headers other) {
        fields.addAll(other.fields);
    }

    public Headers add(String name, String value) {
        fields.add(new Field(name, value));
        return this;
    }

    /** Replace all values of {@code name} with a single value (keeps the position of the first occurrence). */
    public Headers set(String name, String value) {
        int idx = -1;
        for (int i = 0; i < fields.size(); i++) {
            if (fields.get(i).name.equalsIgnoreCase(name)) {
                idx = i;
                break;
            }
        }
        remove(name);
        if (idx < 0 || idx > fields.size()) {
            fields.add(new Field(name, value));
        } else {
            fields.add(idx, new Field(name, value));
        }
        return this;
    }

    public boolean remove(String name) {
        return fields.removeIf(f -> f.name.equalsIgnoreCase(name));
    }

    public String get(String name) {
        for (Field f : fields) {
            if (f.name.equalsIgnoreCase(name)) {
                return f.value;
            }
        }
        return null;
    }

    public List<String> getAll(String name) {
        List<String> out = new ArrayList<>();
        for (Field f : fields) {
            if (f.name.equalsIgnoreCase(name)) {
                out.add(f.value);
            }
        }
        return out;
    }

    public boolean contains(String name) {
        return get(name) != null;
    }

    /** All comma-separated tokens of all values of {@code name}, trimmed and lower-cased. */
    public List<String> tokens(String name) {
        List<String> out = new ArrayList<>();
        for (String v : getAll(name)) {
            for (String t : v.split(",")) {
                String s = t.trim();
                if (!s.isEmpty()) {
                    out.add(s.toLowerCase(Locale.ROOT));
                }
            }
        }
        return out;
    }

    public boolean hasToken(String name, String token) {
        return tokens(name).contains(token.toLowerCase(Locale.ROOT));
    }

    public List<Field> fields() {
        return Collections.unmodifiableList(fields);
    }

    public int size() {
        return fields.size();
    }

    void appendTo(StringBuilder sb) {
        for (Field f : fields) {
            sb.append(f.name).append(": ").append(f.value).append("\r\n");
        }
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder();
        appendTo(sb);
        return sb.toString();
    }
}
