package ltm.lb.balancer.core;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/** Cookie-based session affinity (FR-32). Pure logic: no I/O, no state. */
public final class StickySessions {
    private StickySessions() {
    }

    /**
     * Value of the first cookie called {@code name} across all {@code Cookie} header values (each may hold several
     * {@code name=value} pairs separated by ';'), or null. Surrounding whitespace and double quotes are stripped.
     */
    public static String findCookie(List<String> cookieHeaders, String name) {
        if (cookieHeaders == null || name == null || name.isEmpty()) {
            return null;
        }
        for (String header : cookieHeaders) {
            if (header == null) {
                continue;
            }
            for (String pair : header.split(";")) {
                int eq = pair.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                if (pair.substring(0, eq).trim().equals(name)) {
                    String v = pair.substring(eq + 1).trim();
                    if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) {
                        v = v.substring(1, v.length() - 1);
                    }
                    return v;
                }
            }
        }
        return null;
    }

    /**
     * The backend the cookie pins to, if it is one of {@code eligible} and not in {@code excluded}.
     *
     * @param eligible UP, non-draining backends
     * @param excluded backends already tried in this request (may be null)
     */
    public static Optional<Backend> pinned(List<String> cookieHeaders, String cookieName, Collection<Backend> eligible,
                                           Collection<Backend> excluded) {
        return pinnedById(findCookie(cookieHeaders, cookieName), eligible, excluded);
    }

    static Optional<Backend> pinnedById(String id, Collection<Backend> eligible, Collection<Backend> excluded) {
        if (id == null || id.isEmpty()) {
            return Optional.empty();
        }
        for (Backend b : eligible) {
            if (b.id().equals(id) && (excluded == null || !excluded.contains(b))) {
                return Optional.of(b);
            }
        }
        return Optional.empty();
    }

    /** Value of the Set-Cookie header that pins a client to {@code backendId}. */
    public static String setCookieValue(String cookieName, String backendId) {
        return cookieName + "=" + backendId + "; Path=/; HttpOnly; SameSite=Lax";
    }
}
