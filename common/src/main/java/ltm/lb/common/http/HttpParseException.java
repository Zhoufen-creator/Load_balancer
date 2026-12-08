package ltm.lb.common.http;

import java.io.IOException;

/** Malformed or unacceptable HTTP message. {@link #status()} is the HTTP status to answer with (400, 431, 505...). */
public class HttpParseException extends IOException {
    private final int status;

    public HttpParseException(int status, String message) {
        super(message);
        this.status = status;
    }

    public int status() {
        return status;
    }
}
