package ltm.lb.common.http;

import java.util.List;

/** How a message body is delimited. */
public record BodyFraming(Type type, long length) {
    public enum Type { NONE, CONTENT_LENGTH, CHUNKED, UNTIL_CLOSE }

    public static final BodyFraming NONE = new BodyFraming(Type.NONE, 0);
    public static final BodyFraming CHUNKED = new BodyFraming(Type.CHUNKED, -1);
    public static final BodyFraming UNTIL_CLOSE = new BodyFraming(Type.UNTIL_CLOSE, -1);

    public boolean hasBody() {
        return type != Type.NONE && !(type == Type.CONTENT_LENGTH && length == 0);
    }

    /** Request framing (ARCHITECTURE §5 step 3). */
    public static BodyFraming forRequest(HttpRequestHead head, long maxBodyBytes) throws HttpParseException {
        Headers h = head.headers();
        boolean hasTe = h.contains("Transfer-Encoding");
        boolean hasCl = h.contains("Content-Length");
        if (hasTe && hasCl) {
            throw new HttpParseException(400, "both Transfer-Encoding and Content-Length present");
        }
        if (hasTe) {
            List<String> codings = h.tokens("Transfer-Encoding");
            if (codings.isEmpty() || !codings.get(codings.size() - 1).equals("chunked")) {
                throw new HttpParseException(400, "unsupported Transfer-Encoding");
            }
            if (head.isHttp10()) {
                throw new HttpParseException(400, "Transfer-Encoding in HTTP/1.0 request");
            }
            return CHUNKED;
        }
        if (hasCl) {
            long len = parseContentLength(h);
            if (len > maxBodyBytes) {
                throw new HttpParseException(413, "body of " + len + " bytes exceeds limit " + maxBodyBytes);
            }
            return len == 0 ? NONE : new BodyFraming(Type.CONTENT_LENGTH, len);
        }
        return NONE;
    }

    /** Response framing (ARCHITECTURE §5 step 10). */
    public static BodyFraming forResponse(String requestMethod, HttpResponseHead resp) throws HttpParseException {
        int s = resp.status();
        if ("HEAD".equalsIgnoreCase(requestMethod) || (s >= 100 && s < 200) || s == 204 || s == 304) {
            return NONE;
        }
        Headers h = resp.headers();
        if (h.contains("Transfer-Encoding")) {
            List<String> codings = h.tokens("Transfer-Encoding");
            if (!codings.isEmpty() && codings.get(codings.size() - 1).equals("chunked")) {
                return CHUNKED;
            }
            return UNTIL_CLOSE;
        }
        if (h.contains("Content-Length")) {
            long len = parseContentLength(h);
            return new BodyFraming(Type.CONTENT_LENGTH, len);
        }
        return UNTIL_CLOSE;
    }

    /** Single valid non-negative integer; comma lists / duplicates allowed only when all values are equal. */
    public static long parseContentLength(Headers h) throws HttpParseException {
        Long value = null;
        for (String v : h.getAll("Content-Length")) {
            for (String part : v.split(",", -1)) {
                String t = part.trim();
                if (t.isEmpty() || t.length() > 18 || !t.chars().allMatch(c -> c >= '0' && c <= '9')) {
                    throw new HttpParseException(400, "invalid Content-Length '" + v + "'");
                }
                long l = Long.parseLong(t);
                if (value != null && value != l) {
                    throw new HttpParseException(400, "conflicting Content-Length values");
                }
                value = l;
            }
        }
        if (value == null) {
            throw new HttpParseException(400, "invalid Content-Length");
        }
        return value;
    }
}
