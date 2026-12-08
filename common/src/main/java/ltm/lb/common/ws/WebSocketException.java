package ltm.lb.common.ws;

import java.io.IOException;

/** Protocol violation; {@link #closeCode()} is the RFC 6455 close code to send (1002, 1007, 1009...). */
public class WebSocketException extends IOException {
    private final int closeCode;

    public WebSocketException(int closeCode, String message) {
        super(message);
        this.closeCode = closeCode;
    }

    public int closeCode() {
        return closeCode;
    }
}
