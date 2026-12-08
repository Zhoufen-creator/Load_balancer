package ltm.lb.common.ws;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

import ltm.lb.common.util.IoUtil;

/**
 * One WebSocket connection after the handshake. Writes are serialized by a lock (the only lock held during I/O, rule R2/R7).
 * {@link #readMessage()} must be called from a single reader thread; it answers pings and close frames itself.
 */
public final class WebSocketSession {

    /** A complete data message. */
    public record Message(Opcode type, byte[] data) {
        public String text() {
            return new String(data, StandardCharsets.UTF_8);
        }
    }

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private final boolean serverRole;
    private final int maxMessageBytes;
    private final ReentrantLock writeLock = new ReentrantLock();
    private final AtomicBoolean closeSent = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Map<String, Object> attributes = new ConcurrentHashMap<>();
    private volatile long lastPongNanos = System.nanoTime();
    private volatile long pingSentNanos = 0;
    private volatile int closeCode = FrameCodec.CLOSE_ABNORMAL;
    private final String id;

    public WebSocketSession(String id, Socket socket, InputStream in, OutputStream out, boolean serverRole, int maxMessageBytes) {
        this.id = id;
        this.socket = socket;
        this.in = in;
        this.out = out;
        this.serverRole = serverRole;
        this.maxMessageBytes = maxMessageBytes;
    }

    public String id() {
        return id;
    }

    public Socket socket() {
        return socket;
    }

    public Map<String, Object> attributes() {
        return attributes;
    }

    public boolean isOpen() {
        return !closed.get() && !closeSent.get();
    }

    public int closeCode() {
        return closeCode;
    }

    public long lastPongNanos() {
        return lastPongNanos;
    }

    public long pingSentNanos() {
        return pingSentNanos;
    }

    public void sendText(String text) throws IOException {
        send(new Frame(true, Opcode.TEXT, text.getBytes(StandardCharsets.UTF_8)));
    }

    public void sendBinary(byte[] data) throws IOException {
        send(new Frame(true, Opcode.BINARY, data));
    }

    public void sendPing(byte[] payload) throws IOException {
        pingSentNanos = System.nanoTime();
        send(new Frame(true, Opcode.PING, payload));
    }

    /** Try to send text; on failure close the session. Returns false if it failed. */
    public boolean trySendText(String text) {
        try {
            sendText(text);
            return true;
        } catch (IOException e) {
            closeNow();
            return false;
        }
    }

    private void send(Frame f) throws IOException {
        if (closeSent.get() && f.opcode() != Opcode.CLOSE) {
            throw new IOException("WebSocket closing");
        }
        writeLock.lock();
        try {
            FrameCodec.write(out, f, !serverRole);
        } finally {
            writeLock.unlock();
        }
    }

    /** Send a close frame (once) without closing the socket; the reader loop finishes the handshake. */
    public void sendClose(int code, String reason) {
        if (closeSent.compareAndSet(false, true)) {
            try {
                writeLock.lock();
                try {
                    FrameCodec.write(out, new Frame(true, Opcode.CLOSE, FrameCodec.closePayload(code, reason)), !serverRole);
                } finally {
                    writeLock.unlock();
                }
            } catch (IOException e) {
                closeNow();
            }
        }
    }

    /** Send a close frame and close the socket shortly after (does not wait for the peer's close). */
    public void close(int code, String reason) {
        sendClose(code, reason);
        if (closeCode == FrameCodec.CLOSE_ABNORMAL) {
            closeCode = code;
        }
        closeNow();
    }

    public void closeNow() {
        if (closed.compareAndSet(false, true)) {
            IoUtil.closeQuietly(socket);
            if (socket == null) {
                IoUtil.closeQuietly(out);
                IoUtil.closeQuietly(in);
            }
        }
    }

    /**
     * Read the next complete data message. Pings are answered, pongs recorded, a close frame is echoed.
     *
     * @return the message, or {@code null} when the connection is closed (see {@link #closeCode()})
     * @throws WebSocketException after a protocol error (a close frame with its code has already been sent)
     */
    public Message readMessage() throws IOException {
        ByteArrayOutputStream partial = null;
        Opcode partialType = null;
        try {
            while (true) {
                Frame f = FrameCodec.read(in, serverRole, maxMessageBytes);
                if (f == null) {
                    closeCode = closeSent.get() ? closeCode : FrameCodec.CLOSE_ABNORMAL;
                    closeNow();
                    return null;
                }
                switch (f.opcode()) {
                    case PING -> send(new Frame(true, Opcode.PONG, f.payload()));
                    case PONG -> lastPongNanos = System.nanoTime();
                    case CLOSE -> {
                        byte[] p = f.payload();
                        int code;
                        String reason = "";
                        if (p.length == 0) {
                            code = FrameCodec.CLOSE_NO_STATUS;
                        } else if (p.length == 1) {
                            throw new WebSocketException(FrameCodec.CLOSE_PROTOCOL_ERROR, "invalid close payload");
                        } else {
                            code = ((p[0] & 0xFF) << 8) | (p[1] & 0xFF);
                            reason = decodeUtf8(java.util.Arrays.copyOfRange(p, 2, p.length));
                        }
                        closeCode = code;
                        sendClose(code == FrameCodec.CLOSE_NO_STATUS ? 0 : code, reason);
                        closeNow();
                        return null;
                    }
                    case TEXT, BINARY -> {
                        if (partial != null) {
                            throw new WebSocketException(FrameCodec.CLOSE_PROTOCOL_ERROR, "new message inside fragmented message");
                        }
                        if (f.fin()) {
                            return finish(f.opcode(), f.payload());
                        }
                        partial = new ByteArrayOutputStream();
                        partial.write(f.payload());
                        partialType = f.opcode();
                    }
                    case CONTINUATION -> {
                        if (partial == null) {
                            throw new WebSocketException(FrameCodec.CLOSE_PROTOCOL_ERROR, "continuation without start");
                        }
                        if ((long) partial.size() + f.payload().length > maxMessageBytes) {
                            throw new WebSocketException(FrameCodec.CLOSE_TOO_BIG, "message too big");
                        }
                        partial.write(f.payload());
                        if (f.fin()) {
                            byte[] data = partial.toByteArray();
                            Opcode t = partialType;
                            partial = null;
                            return finish(t, data);
                        }
                    }
                    default -> throw new WebSocketException(FrameCodec.CLOSE_PROTOCOL_ERROR, "unexpected opcode");
                }
            }
        } catch (WebSocketException e) {
            closeCode = e.closeCode();
            sendClose(e.closeCode(), e.getMessage());
            closeNow();
            throw e;
        } catch (IOException e) {
            closeNow();
            if (closeSent.get()) {
                return null;
            }
            throw e;
        }
    }

    private Message finish(Opcode type, byte[] data) throws WebSocketException {
        if (type == Opcode.TEXT) {
            decodeUtf8(data);
        }
        return new Message(type, data);
    }

    private static String decodeUtf8(byte[] data) throws WebSocketException {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(data)).toString();
        } catch (CharacterCodingException e) {
            throw new WebSocketException(FrameCodec.CLOSE_INVALID_DATA, "invalid UTF-8");
        }
    }
}
