package ltm.lb.backend;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Semaphore;

import javax.imageio.ImageIO;

import ltm.lb.common.server.MiniHttpServer.Request;
import ltm.lb.common.server.MiniHttpServer.Response;

/** Bounded demo workloads. Only compressed samples are shared across requests. */
final class Workloads {
    private static final Map<String, Integer> LIMITS = Map.of("light", 600000, "medium", 1800000, "heavy", 4500000);
    private static final Map<String, Integer> DELAYS = Map.of("light", 20, "medium", 100, "heavy", 500);
    private static final Map<String, String> SIZES = Map.of("light", "512", "medium", "1080p", "heavy", "1440p");
    private final String id;
    // Leave room for the rest of the JVM even on small demo heaps. Waiters remain in inFlight.
    static final int IMAGE_SLOTS = imageSlots(System.getenv("IMAGE_MAX_CONCURRENT"));
    private final Semaphore images = new Semaphore(IMAGE_SLOTS, true);

    static int imageSlots(String value) {
        if (value == null) return Math.clamp(Runtime.getRuntime().maxMemory() / (96L << 20), 1, 8);
        int slots = Integer.parseInt(value);
        if (slots < 1 || slots > 8) throw new IllegalArgumentException("IMAGE_MAX_CONCURRENT must be 1..8");
        return slots;
    }

    Workloads(String id) {
        this.id = id;
        ImageIO.setUseCache(false);
    }

    private static String param(Request r, String key, String fallback) {
        String value = r.param(key);
        return value == null ? fallback : value;
    }

    private static int number(Request r, String key, Map<String, Integer> defaults) {
        try {
            if (r.param(key) != null) return Integer.parseInt(r.param(key));
            return defaults.getOrDefault(param(r, "mode", "medium"), -1);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static double elapsed(long start) {
        return Math.round((System.nanoTime() - start) / 1000.0) / 1000.0;
    }

    private Response result(Response response, double ms) {
        return response.header("Cache-Control", "no-store").header("X-Backend-Id", id)
                .header("X-Processing-Time-Ms", Double.toString(ms));
    }

    Response prime(Request r) {
        int limit = number(r, "limit", LIMITS);
        if (limit < 2 || limit > 5000000) return Response.text(400, "Use limit 2..5000000 or mode light/medium/heavy");
        long start = System.nanoTime();
        int count = 1, last = 2;
        for (int n = 3; n <= limit; n += 2) {
            if (n > 3 && n % 3 == 0) continue;
            boolean prime = true;
            for (int k = 5; k * k <= n; k += 6) {
                if (n % k == 0 || n % (k + 2) == 0) {
                    prime = false;
                    break;
                }
            }
            if (prime) {
                count++;
                last = n;
            }
        }
        double ms = elapsed(start);
        return result(Response.json(200, Map.of("serverId", id, "limit", limit, "primeCount", count,
                "maxPrime", last, "elapsedMs", ms)), ms);
    }

    Response sleep(Request r) throws InterruptedException {
        int delay = number(r, "ms", DELAYS);
        if (delay < 0 || delay > 5000) return Response.text(400, "Use ms 0..5000 or mode light/medium/heavy");
        long start = System.nanoTime();
        Thread.sleep(delay);
        double ms = elapsed(start);
        return result(Response.json(200, Map.of("serverId", id, "sleptMs", delay, "elapsedMs", ms)), ms);
    }

    private static byte[] jpeg(BufferedImage image) throws IOException {
        var out = new ByteArrayOutputStream();
        if (!ImageIO.write(image, "jpeg", out)) throw new IOException("JPEG writer unavailable");
        return out.toByteArray();
    }

    // Deterministic mountain landscape with fine texture, identical on each backend.
    private static byte[] landscape(int w, int h) throws IOException {
        BufferedImage image = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Random noise = new Random(42);
        for (int x = 0; x < w; x++) {
            double u = (double) x / w;
            double far = .52 + .11 * Math.sin(7 * u) + .042 * Math.sin(33 * u) + .02 * Math.cos(71 * u);
            double near = .74 - .12 * Math.sin(6 * u) + .035 * Math.sin(21 * u);
            for (int y = 0; y < h; y++) {
                double v = (double) y / h;
                double dx = (x - .68 * w) / h, dy = v - .31;
                int grain = noise.nextInt(19) - 9;
                int rgb;
                if (v > near) rgb = 0x123549;
                else if (v > far) rgb = 0x396782;
                else if (dx * dx + dy * dy < .012) rgb = 0xf6de9b;
                else rgb = new Color((int) (60 + 180 * v), (int) (112 + 86 * v), (int) (180 - 52 * v)).getRGB();
                image.setRGB(x, y, rgb + grain * 0x010101);
            }
        }
        return jpeg(image);
    }

    private static final class Samples {
        static final Map<String, byte[]> DATA = generate();

        static Map<String, byte[]> generate() {
            try {
                return Map.of("512", landscape(512, 512), "1080p", landscape(1920, 1080), "1440p", landscape(2560, 1440));
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    static void warmupImages() {
        // Initialize the shared cache before accepting the first benchmark request.
        Samples.DATA.size();
    }

    Response image(Request r) throws IOException, InterruptedException {
        String size = param(r, "size", SIZES.get(param(r, "mode", "medium")));
        byte[] source = size == null ? null : Samples.DATA.get(size);
        if (source == null) return Response.text(400, "Use size 512/1080p/1440p or mode light/medium/heavy");
        String output = param(r, "output", "json");
        if ("original".equals(output)) return new Response(200, "image/jpeg", source).header("Cache-Control", "no-store");
        if (!"json".equals(output) && !"image".equals(output)) return Response.text(400, "Invalid output");
        String target = param(r, "target", switch (size) {
            case "512" -> "256x256";
            case "1080p" -> "640x360";
            default -> "1280x720";
        });
        if (!target.matches("[1-9][0-9]{0,3}x[1-9][0-9]{0,3}")) return Response.text(400, "Use target WIDTHxHEIGHT");
        String[] dims = target.split("x");
        int w = Integer.parseInt(dims[0]), h = Integer.parseInt(dims[1]);
        if (w > 1920 || h > 1080) return Response.text(400, "Maximum target 1920x1080");
        images.acquire();
        try {
            long start = System.nanoTime();
            var input = ImageIO.read(new ByteArrayInputStream(source));
            var resized = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = resized.createGraphics();
            try {
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                g.drawImage(input, 0, 0, w, h, null);
            } finally {
                g.dispose();
            }
            byte[] bytes = jpeg(resized);
            double ms = elapsed(start);
            Response response = "image".equals(output) ? new Response(200, "image/jpeg", bytes)
                    : Response.json(200, Map.of("serverId", id, "originalSize", input.getWidth() + "x" + input.getHeight(),
                            "targetSize", target, "format", "jpeg", "outputBytes", bytes.length, "elapsedMs", ms));
            return result(response, ms);
        } finally {
            images.release();
        }
    }
}
