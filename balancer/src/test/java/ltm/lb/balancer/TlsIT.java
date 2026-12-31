package ltm.lb.balancer;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.TrustManagerFactory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import ltm.lb.backend.BackendApp;
import ltm.lb.balancer.config.LbConfig;
import ltm.lb.balancer.proxy.TlsListener;

class TlsIT {
    @Test
    void bothListenersAndWebSocketShareThePool(@TempDir Path dir) throws Exception {
        Path store = dir.resolve("test.p12");
        Path password = Files.writeString(dir.resolve("password"), "test-only-123");
        String tool = System.getProperty("os.name").startsWith("Windows") ? "keytool.exe" : "keytool";
        var keytool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", tool).toString(),
                "-genkeypair", "-alias", "demo", "-storetype", "PKCS12", "-keystore", store.toString(),
                "-storepass:file", password.toString(), "-keyalg", "EC", "-dname", "CN=localhost",
                "-ext", "SAN=IP:127.0.0.1", "-validity", "1").inheritIO().start();
        assertTrue(keytool.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, keytool.exitValue());
        var identity = TlsListener.load(8443, store, password);
        var keys = KeyStore.getInstance(store.toFile(), Files.readString(password).toCharArray());
        var tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tm.init(keys);
        var tls = SSLContext.getInstance("TLS");
        tls.init(null, tm.getTrustManagers(), null);
        assertThrows(IOException.class, () -> TlsListener.load(8443, store, Files.writeString(password, "wrong")));

        var backend = new BackendApp(new BackendApp.Options("A", "127.0.0.1", 0, "#000000", 0, 0, null)).start();
        var c = new LbConfig();
        c.listen.host = "127.0.0.1";
        c.listen.port = c.admin.port = 0;
        c.timeouts.clientHeaderMs = 1500;
        c.logging.accessLog = false;
        c.backends.add(new LbConfig.BackendDef("A", "127.0.0.1", backend.port(), 1));
        var lb = new LoadBalancer(c);
        try (var client = HttpClient.newBuilder().sslContext(tls).version(HttpClient.Version.HTTP_1_1).build();
             var untrusted = HttpClient.newHttpClient()) {
            lb.start(new TlsListener(0, identity.context()));
            String host = "127.0.0.1:" + lb.httpsPort();
            var request = HttpRequest.newBuilder(URI.create("https://" + host + "/api/info"))
                    .timeout(Duration.ofSeconds(5)).build();
            assertThrows(SSLHandshakeException.class, () -> untrusted.send(request, HttpResponse.BodyHandlers.discarding()));
            for (int i = 0; i < 2; i++) {
                var response = client.send(request, HttpResponse.BodyHandlers.ofString());
                assertEquals(200, response.statusCode());
                assertEquals("A", response.headers().firstValue("X-Served-By").orElseThrow());
                assertEquals("TLSv1.3", response.sslSession().orElseThrow().getProtocol());
            }
            var plain = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + lb.port() + "/api/info")).build();
            assertEquals(200, client.send(plain, HttpResponse.BodyHandlers.discarding()).statusCode());
            var welcome = new CompletableFuture<String>();
            var ws = client.newWebSocketBuilder().buildAsync(URI.create("wss://" + host + "/ws/live"),
                    new WebSocket.Listener() {
                        @Override
                        public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
                            welcome.complete(data.toString());
                            socket.request(1);
                            return null;
                        }
                    }).get(5, TimeUnit.SECONDS);
            try {
                assertTrue(welcome.get(5, TimeUnit.SECONDS).contains("welcome"));
                assertEquals(1, lb.metrics().activeTunnels.get());
            } finally {
                ws.abort();
            }
            LoadBalancerIT.waitUntil(() -> lb.metrics().activeTunnels.get() == 0, 3000, "WSS released");
            try (var pending = new Socket("127.0.0.1", lb.httpsPort())) {
                pending.setSoTimeout(4000);
                // JSSE may first send TLS alerts (record type 21) before EOF.
                var in = new java.io.DataInputStream(pending.getInputStream());
                for (int type = in.read(); type != -1; type = in.read()) {
                    assertEquals(21, type);
                    in.readUnsignedShort(); // legacy record version
                    assertEquals(2, in.readUnsignedShort());
                    in.readUnsignedShort(); // alert level and description
                }
            }
        } finally {
            lb.stop(200);
            backend.kill();
        }
    }
}
