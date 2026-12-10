package ltm.lb.balancer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import ltm.lb.backend.BackendApp;
import ltm.lb.balancer.config.LbConfig;
import ltm.lb.balancer.core.Backend;
import ltm.lb.balancer.core.StickySessions;

class StickySessionsTest {
    private static Backend b(String id) {
        return new Backend(id, "127.0.0.1", 1000, 1);
    }

    // ------------------------------------------------------------------ cookie parsing

    @Test
    void findsCookieAmongSeveralSeparatedBySemicolon() {
        assertEquals("B", StickySessions.findCookie(List.of("a=1; LB_STICKY=B; z=9"), "LB_STICKY"));
        assertEquals("B", StickySessions.findCookie(List.of("LB_STICKY=B"), "LB_STICKY"));
        assertEquals("B", StickySessions.findCookie(List.of("a=1;LB_STICKY=B"), "LB_STICKY"));
    }

    @Test
    void findsCookieAcrossRepeatedCookieHeaders() {
        assertEquals("C", StickySessions.findCookie(List.of("a=1", "b=2; LB_STICKY=C"), "LB_STICKY"));
    }

    @Test
    void cookieNameMatchIsExactAndMissingGivesNull() {
        assertNull(StickySessions.findCookie(List.of("XLB_STICKY=A; LB_STICKY2=B"), "LB_STICKY"));
        assertNull(StickySessions.findCookie(List.of(), "LB_STICKY"));
        assertNull(StickySessions.findCookie(null, "LB_STICKY"));
        assertNull(StickySessions.findCookie(List.of("garbage; =x"), "LB_STICKY"));
    }

    @Test
    void stripsWhitespaceAndQuotes() {
        assertEquals("A", StickySessions.findCookie(List.of("  LB_STICKY = \"A\" "), "LB_STICKY"));
    }

    @Test
    void usesCustomName() {
        assertEquals("A", StickySessions.findCookie(List.of("LB_STICKY=B; my_sid=A"), "my_sid"));
    }

    // ------------------------------------------------------------------ pinned backend / fallback

    @Test
    void pinsToEligibleBackend() {
        Backend a = b("A");
        Backend bb = b("B");
        Optional<Backend> p = StickySessions.pinned(List.of("LB_STICKY=B"), "LB_STICKY", List.of(a, bb), List.of());
        assertTrue(p.isPresent());
        assertEquals(bb, p.get());
    }

    @Test
    void noPinWhenCookieAbsentOrUnknownOrNotEligible() {
        Backend a = b("A");
        assertTrue(StickySessions.pinned(List.of(), "LB_STICKY", List.of(a), null).isEmpty());
        assertTrue(StickySessions.pinned(List.of("LB_STICKY=ghost"), "LB_STICKY", List.of(a), null).isEmpty());
        // "B" is DOWN/draining, hence absent from the eligible list
        assertTrue(StickySessions.pinned(List.of("LB_STICKY=B"), "LB_STICKY", List.of(a), null).isEmpty());
        assertTrue(StickySessions.pinned(List.of("LB_STICKY="), "LB_STICKY", List.of(a), null).isEmpty());
    }

    @Test
    void excludedBackendIsNotPinned() {
        Backend a = b("A");
        Backend bb = b("B");
        List<Backend> excluded = new ArrayList<>(List.of(bb));
        assertTrue(StickySessions.pinned(List.of("LB_STICKY=B"), "LB_STICKY", List.of(a, bb), excluded).isEmpty());
    }

    // ------------------------------------------------------------------ Set-Cookie

    @Test
    void setCookieFormat() {
        assertEquals("LB_STICKY=B; Path=/; HttpOnly; SameSite=Lax", StickySessions.setCookieValue("LB_STICKY", "B"));
        assertEquals("sid=app-1; Path=/; HttpOnly; SameSite=Lax", StickySessions.setCookieValue("sid", "app-1"));
    }

    // ------------------------------------------------------------------ end to end through the proxy

    private static HttpResponse<String> get(HttpClient http, LoadBalancer lb, String cookie) throws Exception {
        HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + lb.port() + "/")).timeout(Duration.ofSeconds(10)).GET();
        if (cookie != null) {
            rb.header("Cookie", cookie);
        }
        return http.send(rb.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void runProxy(boolean sticky) throws Exception {
        List<BackendApp> apps = new ArrayList<>();
        LoadBalancer lb = null;
        try {
            LbConfig c = new LbConfig();
            c.listen.host = "127.0.0.1";
            c.listen.port = 0;
            c.admin.port = 0;
            c.healthCheck.intervalMs = 200;
            c.healthCheck.timeoutMs = 100;
            c.logging.accessLog = false;
            c.rateLimit.enabled = false;
            c.stickyCookie.enabled = sticky;
            for (String id : List.of("A", "B", "C")) {
                BackendApp app = new BackendApp(new BackendApp.Options(id, "127.0.0.1", 0, "#000000", 0, 0, null)).start();
                apps.add(app);
                c.backends.add(new LbConfig.BackendDef(id, "127.0.0.1", app.port(), 1));
            }
            lb = new LoadBalancer(c).start();
            long end = System.currentTimeMillis() + 3000;
            while (lb.pool().eligible().size() < 3 && System.currentTimeMillis() < end) {
                Thread.sleep(20);
            }
            HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

            HttpResponse<String> first = get(http, lb, null);
            String served = first.headers().firstValue("X-Served-By").orElseThrow();
            List<String> setCookies = first.headers().allValues("Set-Cookie");
            if (!sticky) {
                assertTrue(setCookies.isEmpty());
                return;
            }
            assertEquals(List.of("LB_STICKY=" + served + "; Path=/; HttpOnly; SameSite=Lax"), setCookies);

            // pinned: always the same backend, no new Set-Cookie (cookie among others)
            for (int i = 0; i < 6; i++) {
                HttpResponse<String> r = get(http, lb, "x=1; LB_STICKY=" + served + "; y=2");
                assertEquals(served, r.headers().firstValue("X-Served-By").orElseThrow());
                assertTrue(r.headers().allValues("Set-Cookie").isEmpty());
            }

            // pinned backend draining: balanced normally, new cookie for the chosen backend
            lb.pool().find(served).orElseThrow().draining(true);
            HttpResponse<String> moved = get(http, lb, "LB_STICKY=" + served);
            String now = moved.headers().firstValue("X-Served-By").orElseThrow();
            assertTrue(!now.equals(served));
            assertEquals(List.of("LB_STICKY=" + now + "; Path=/; HttpOnly; SameSite=Lax"), moved.headers().allValues("Set-Cookie"));

            // unknown backend id in cookie
            HttpResponse<String> unknown = get(http, lb, "LB_STICKY=ghost");
            assertEquals(1, unknown.headers().allValues("Set-Cookie").size());
        } finally {
            if (lb != null) {
                lb.stop(200);
            }
            apps.forEach(BackendApp::kill);
        }
    }

    @Test
    void proxyAddsAndHonoursStickyCookie() throws Exception {
        runProxy(true);
    }

    @Test
    void proxyAddsNoCookieWhenDisabled() throws Exception {
        runProxy(false);
    }
}
