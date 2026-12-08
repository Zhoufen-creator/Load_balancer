package ltm.lb.common.ws;

public enum Opcode {
    CONTINUATION(0x0), TEXT(0x1), BINARY(0x2), CLOSE(0x8), PING(0x9), PONG(0xA);

    public final int code;

    Opcode(int code) {
        this.code = code;
    }

    public boolean isControl() {
        return code >= 0x8;
    }

    public static Opcode of(int code) {
        for (Opcode o : values()) {
            if (o.code == code) {
                return o;
            }
        }
        return null;
    }
}
