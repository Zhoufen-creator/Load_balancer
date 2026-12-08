package ltm.lb.common.ws;

/** One WebSocket frame (payload already unmasked). */
public record Frame(boolean fin, Opcode opcode, byte[] payload) {
    public static Frame text(String s) {
        return new Frame(true, Opcode.TEXT, s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
}
