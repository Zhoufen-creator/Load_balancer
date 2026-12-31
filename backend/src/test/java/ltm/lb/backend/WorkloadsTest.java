package ltm.lb.backend;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import ltm.lb.common.util.Json;

import static org.junit.jupiter.api.Assertions.*;

class WorkloadsTest {
    final BackendApp app;
    final HttpClient http = HttpClient.newHttpClient();

    WorkloadsTest() throws Exception {
        app = new BackendApp(new BackendApp.Options("A", "127.0.0.1", 0, "#111", 0, 2, null)).start();
    }

    @AfterEach
    void close() {
        app.kill();
        http.close();
    }

    private HttpResponse<byte[]> get(String resource) throws Exception {
        var uri = URI.create("http://127.0.0.1:" + app.port() + "/api/" + resource);
        return http.send(HttpRequest.newBuilder(uri).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    @Test
    void explicitImageCapacityIsBounded() {
        assertEquals(3, Workloads.imageSlots("3"));
        assertThrows(IllegalArgumentException.class, () -> Workloads.imageSlots("0"));
        assertThrows(IllegalArgumentException.class, () -> Workloads.imageSlots("9"));
    }

    @Test
    void primesInclusiveAndBounded() throws Exception {
        var result = Json.parseObject(new String(get("prime?limit=101").body(), java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(26, result.get("primeCount").getAsInt());
        assertEquals(101, result.get("maxPrime").getAsInt());
        assertEquals(400, get("prime?limit=5000001").statusCode());
        assertEquals(400, get("prime?mode=bad").statusCode());
        assertEquals(200, get("sleep?ms=0").statusCode());
        assertEquals(400, get("sleep?ms=-1").statusCode());
        assertEquals(0, app.inFlight());
    }

    @Test
    void sameJpegPipelineForMetadataAndBinary() throws Exception {
        String path = "image/resize?size=1080p&target=320x180";
        var meta = Json.parseObject(new String(get(path).body(), java.nio.charset.StandardCharsets.UTF_8));
        var binary = get(path + "&output=image");
        assertFalse(ImageIO.getUseCache());
        assertEquals("A", binary.headers().firstValue("X-Backend-Id").orElseThrow());
        assertEquals("no-store", binary.headers().firstValue("Cache-Control").orElseThrow());
        assertTrue(Double.parseDouble(binary.headers().firstValue("X-Processing-Time-Ms").orElseThrow()) > 0);
        assertEquals(binary.body().length, meta.get("outputBytes").getAsInt());
        var image = ImageIO.read(new ByteArrayInputStream(binary.body()));
        assertEquals(320, image.getWidth());
        assertEquals(180, image.getHeight());
        assertEquals(400, get("image/resize?target=9999x9999").statusCode());
        assertEquals(400, get("image/resize?size=invalid").statusCode());
    }
}
