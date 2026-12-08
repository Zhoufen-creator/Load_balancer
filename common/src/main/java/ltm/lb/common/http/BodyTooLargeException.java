package ltm.lb.common.http;

import java.io.IOException;

public class BodyTooLargeException extends IOException {
    public BodyTooLargeException(String message) {
        super(message);
    }
}
