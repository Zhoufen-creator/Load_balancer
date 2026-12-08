package ltm.lb.common.http;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BodyCopierTest {
    static byte[] b(String s) {
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "5\r\nhello\r\n0\r\n\r\n",
            "1\r\na\r\n2\r\nbc\r\n3\r\ndef\r\n0\r\n\r\n",
            "5;name=value\r\nhello\r\n0;x\r\n\r\n",
            "A\r\n0123456789\r\n0\r\n\r\n",
            "a\r\n0123456789\r\n0\r\nX-Trailer: 1\r\nY: 2\r\n\r\n"
    })
    void chunkedPassThroughIsByteIdenticalAndStopsAtEnd(String body) throws IOException {
        InputStream in = new ByteArrayInputStream(b(body + "NEXT"));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        BodyCopier.copy(in, out, BodyFraming.CHUNKED, 1_000_000);
        assertArrayEquals(b(body), out.toByteArray());
        assertEquals('N', in.read());
    }

    @Test
    void chunkedDecode() throws IOException {
        byte[] d = BodyCopier.readFully(new ByteArrayInputStream(b("5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n")), BodyFraming.CHUNKED, 100);
        assertEquals("hello world", new String(d, StandardCharsets.ISO_8859_1));
    }

    @Test
    void chunkedErrors() {
        assertThrows(IOException.class, () -> copyChunked("zz\r\nhello\r\n0\r\n\r\n", 100));
        assertThrows(IOException.class, () -> copyChunked("5\r\nhelloXX0\r\n\r\n", 100));
        assertThrows(EOFException.class, () -> copyChunked("5\r\nhel", 100));
        assertThrows(EOFException.class, () -> copyChunked("5\r\nhello\r\n", 100));
        assertThrows(BodyTooLargeException.class, () -> copyChunked("5\r\nhello\r\n5\r\nhello\r\n0\r\n\r\n", 8));
    }

    static void copyChunked(String s, long max) throws IOException {
        BodyCopier.copy(new ByteArrayInputStream(b(s)), new ByteArrayOutputStream(), BodyFraming.CHUNKED, max);
    }

    @Test
    void contentLength() throws IOException {
        InputStream in = new ByteArrayInputStream(b("helloNEXT"));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertEquals(5, BodyCopier.copy(in, out, new BodyFraming(BodyFraming.Type.CONTENT_LENGTH, 5), 100));
        assertEquals("hello", out.toString(StandardCharsets.ISO_8859_1));
        assertEquals('N', in.read());
        assertThrows(EOFException.class, () -> BodyCopier.copy(new ByteArrayInputStream(b("hel")), new ByteArrayOutputStream(),
                new BodyFraming(BodyFraming.Type.CONTENT_LENGTH, 5), 100));
    }

    @Test
    void untilClose() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertEquals(8, BodyCopier.copy(new ByteArrayInputStream(b("whatever")), out, BodyFraming.UNTIL_CLOSE, 100));
    }
}
