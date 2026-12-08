package ltm.lb.common.ws;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.SecureRandom;

/** RFC 6455 §5 frame encoding/decoding. */
public final class FrameCodec {
    public static final int CLOSE_NORMAL = 1000;
    public static final int CLOSE_GOING_AWAY = 1001;
    public static final int CLOSE_PROTOCOL_ERROR = 1002;
    public static final int CLOSE_NO_STATUS = 1005;
    public static final int CLOSE_ABNORMAL = 1006;
    public static final int CLOSE_INVALID_DATA = 1007;
    public static final int CLOSE_TOO_BIG = 1009;

    private static final SecureRandom RANDOM = new SecureRandom();

    private FrameCodec() {
    }

    /**
     * Read one frame.
     *
     * @param serverRole true when reading frames sent by a client (they must be masked)
     * @param maxPayload largest accepted payload (→ 1009)
     * @return the frame, or {@code null} on clean EOF before the first byte
     */
    public static Frame read(InputStream in, boolean serverRole, long maxPayload) throws IOException {
        int b0 = in.read();
        if (b0 < 0) {
            return null;
        }
        int b1 = readByte(in);
        boolean fin = (b0 & 0x80) != 0;
        if ((b0 & 0x70) != 0) {
            throw new WebSocketException(CLOSE_PROTOCOL_ERROR, "reserved bits set");
        }
        Opcode op = Opcode.of(b0 & 0x0F);
        if (op == null) {
            throw new WebSocketException(CLOSE_PROTOCOL_ERROR, "unknown opcode " + (b0 & 0x0F));
        }
        boolean masked = (b1 & 0x80) != 0;
        if (serverRole && !masked) {
            throw new WebSocketException(CLOSE_PROTOCOL_ERROR, "client frame not masked");
        }
        if (!serverRole && masked) {
            throw new WebSocketException(CLOSE_PROTOCOL_ERROR, "server frame must not be masked");
        }
        long len = b1 & 0x7F;
        if (len == 126) {
            len = ((long) readByte(in) << 8) | readByte(in);
        } else if (len == 127) {
            len = 0;
            for (int i = 0; i < 8; i++) {
                len = (len << 8) | readByte(in);
            }
            if (len < 0) {
                throw new WebSocketException(CLOSE_PROTOCOL_ERROR, "invalid payload length");
            }
        }
        if (op.isControl()) {
            if (len > 125) {
                throw new WebSocketException(CLOSE_PROTOCOL_ERROR, "control frame payload > 125");
            }
            if (!fin) {
                throw new WebSocketException(CLOSE_PROTOCOL_ERROR, "fragmented control frame");
            }
        }
        if (len > maxPayload) {
            throw new WebSocketException(CLOSE_TOO_BIG, "frame of " + len + " bytes exceeds " + maxPayload);
        }
        byte[] mask = null;
        if (masked) {
            mask = new byte[4];
            readFully(in, mask);
        }
        byte[] payload = new byte[(int) len];
        readFully(in, payload);
        if (mask != null) {
            for (int i = 0; i < payload.length; i++) {
                payload[i] ^= mask[i & 3];
            }
        }
        return new Frame(fin, op, payload);
    }

    /** Encode a frame; {@code mask} must be true for client→server frames. */
    public static byte[] encode(Frame f, boolean mask) {
        byte[] p = f.payload() == null ? new byte[0] : f.payload();
        ByteArrayOutputStream out = new ByteArrayOutputStream(p.length + 14);
        out.write((f.fin() ? 0x80 : 0) | f.opcode().code);
        int maskBit = mask ? 0x80 : 0;
        if (p.length <= 125) {
            out.write(maskBit | p.length);
        } else if (p.length <= 0xFFFF) {
            out.write(maskBit | 126);
            out.write((p.length >>> 8) & 0xFF);
            out.write(p.length & 0xFF);
        } else {
            out.write(maskBit | 127);
            long l = p.length;
            for (int i = 7; i >= 0; i--) {
                out.write((int) ((l >>> (8 * i)) & 0xFF));
            }
        }
        if (mask) {
            byte[] key = new byte[4];
            RANDOM.nextBytes(key);
            out.write(key, 0, 4);
            byte[] m = new byte[p.length];
            for (int i = 0; i < p.length; i++) {
                m[i] = (byte) (p[i] ^ key[i & 3]);
            }
            out.write(m, 0, m.length);
        } else {
            out.write(p, 0, p.length);
        }
        return out.toByteArray();
    }

    public static void write(OutputStream out, Frame f, boolean mask) throws IOException {
        out.write(encode(f, mask));
        out.flush();
    }

    public static byte[] closePayload(int code, String reason) {
        if (code <= 0) {
            return new byte[0];
        }
        byte[] r = reason == null ? new byte[0] : reason.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (r.length > 123) {
            r = java.util.Arrays.copyOf(r, 123);
        }
        byte[] p = new byte[2 + r.length];
        p[0] = (byte) (code >>> 8);
        p[1] = (byte) code;
        System.arraycopy(r, 0, p, 2, r.length);
        return p;
    }

    private static int readByte(InputStream in) throws IOException {
        int b = in.read();
        if (b < 0) {
            throw new EOFException("connection closed inside frame");
        }
        return b;
    }

    private static void readFully(InputStream in, byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n < 0) {
                throw new EOFException("connection closed inside frame");
            }
            off += n;
        }
    }
}
