package ltm.lb.common.http;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Streams a message body from {@code in} to {@code out} according to its framing. Chunked bodies are passed through
 * byte-for-byte while being parsed to find their exact end. Never reads past the end of the body.
 */
public final class BodyCopier {
    private static final int MAX_CHUNK_LINE = 4096;

    private BodyCopier() {
    }

    /** @return number of body bytes copied (wire bytes for chunked) */
    public static long copy(InputStream in, OutputStream out, BodyFraming framing, long maxBodyBytes) throws IOException {
        return switch (framing.type()) {
            case NONE -> 0;
            case CONTENT_LENGTH -> copyFixed(in, out, framing.length(), maxBodyBytes);
            case UNTIL_CLOSE -> copyUntilClose(in, out, maxBodyBytes);
            case CHUNKED -> copyChunked(in, out, maxBodyBytes, false);
        };
    }

    /** Read and decode a whole body into memory (for small servers). */
    public static byte[] readFully(InputStream in, BodyFraming framing, long maxBodyBytes) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        switch (framing.type()) {
            case NONE -> {
            }
            case CONTENT_LENGTH -> copyFixed(in, bos, framing.length(), maxBodyBytes);
            case UNTIL_CLOSE -> copyUntilClose(in, bos, maxBodyBytes);
            case CHUNKED -> copyChunked(in, bos, maxBodyBytes, true);
        }
        return bos.toByteArray();
    }

    static long copyFixed(InputStream in, OutputStream out, long length, long max) throws IOException {
        if (length > max) {
            throw new BodyTooLargeException("body exceeds " + max + " bytes");
        }
        byte[] buf = new byte[16 * 1024];
        long remaining = length;
        while (remaining > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
            if (n < 0) {
                throw new EOFException("body truncated: " + remaining + " bytes missing");
            }
            out.write(buf, 0, n);
            remaining -= n;
            if (in.available() == 0) {
                out.flush();
            }
        }
        out.flush();
        return length;
    }

    static long copyUntilClose(InputStream in, OutputStream out, long max) throws IOException {
        byte[] buf = new byte[16 * 1024];
        long total = 0;
        int n;
        while ((n = in.read(buf)) >= 0) {
            total += n;
            if (total > max) {
                throw new BodyTooLargeException("body exceeds " + max + " bytes");
            }
            out.write(buf, 0, n);
            if (in.available() == 0) {
                out.flush();
            }
        }
        out.flush();
        return total;
    }

    static long copyChunked(InputStream in, OutputStream out, long max, boolean decode) throws IOException {
        long wire = 0;
        long data = 0;
        byte[] buf = new byte[16 * 1024];
        while (true) {
            byte[] line = readLine(in);
            wire += line.length;
            if (!decode) {
                out.write(line);
            }
            long size = parseChunkSize(line);
            if (size == 0) {
                // trailers until empty line
                while (true) {
                    byte[] t = readLine(in);
                    wire += t.length;
                    if (!decode) {
                        out.write(t);
                    }
                    if (isEmptyLine(t)) {
                        out.flush();
                        return decode ? data : wire;
                    }
                }
            }
            data += size;
            if (data > max) {
                throw new BodyTooLargeException("chunked body exceeds " + max + " bytes");
            }
            long remaining = size;
            while (remaining > 0) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
                if (n < 0) {
                    throw new EOFException("chunked body truncated");
                }
                out.write(buf, 0, n);
                remaining -= n;
                wire += n;
            }
            byte[] crlf = readLine(in);
            if (!isEmptyLine(crlf)) {
                throw new IOException("missing CRLF after chunk data");
            }
            wire += crlf.length;
            if (!decode) {
                out.write(crlf);
            }
            if (in.available() == 0) {
                out.flush();
            }
        }
    }

    private static boolean isEmptyLine(byte[] l) {
        return (l.length == 2 && l[0] == '\r' && l[1] == '\n') || (l.length == 1 && l[0] == '\n');
    }

    /** Reads one line including its terminator. */
    private static byte[] readLine(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(16);
        while (true) {
            int b = in.read();
            if (b < 0) {
                throw new EOFException("chunked body truncated");
            }
            bos.write(b);
            if (b == '\n') {
                return bos.toByteArray();
            }
            if (bos.size() > MAX_CHUNK_LINE) {
                throw new IOException("chunk line too long");
            }
        }
    }

    static long parseChunkSize(byte[] line) throws IOException {
        String s = new String(line, StandardCharsets.ISO_8859_1);
        if (!s.endsWith("\n")) {
            throw new IOException("missing chunk line terminator");
        }
        s = s.endsWith("\r\n") ? s.substring(0, s.length() - 2) : s.substring(0, s.length() - 1);
        int semi = s.indexOf(';');
        String hex = (semi >= 0 ? s.substring(0, semi) : s).trim();
        if (hex.isEmpty() || hex.length() > 15) {
            throw new IOException("invalid chunk size '" + hex + "'");
        }
        for (int i = 0; i < hex.length(); i++) {
            if (Character.digit(hex.charAt(i), 16) < 0) {
                throw new IOException("invalid chunk size '" + hex + "'");
            }
        }
        return Long.parseLong(hex, 16);
    }
}
