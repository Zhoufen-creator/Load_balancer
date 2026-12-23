package ltm.lb.balancer.proxy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.Arrays;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;

/** Optional TLS endpoint for the data plane. Only the server receives the private key. */
public record TlsListener(int port, SSLContext context) {
    public static TlsListener load(int port, Path store, Path passwordFile) throws IOException {
        if (port < 1 || port > 65535) throw new IOException("Invalid TLS port");
        char[] password = Files.readString(passwordFile).stripTrailing().toCharArray();
        try (var input = Files.newInputStream(store)) {
            KeyStore keys = KeyStore.getInstance("PKCS12");
            keys.load(input, password);
            boolean found = false;
            for (var aliases = keys.aliases(); aliases.hasMoreElements();) {
                String alias = aliases.nextElement();
                if (keys.entryInstanceOf(alias, KeyStore.PrivateKeyEntry.class)) {
                    ((java.security.cert.X509Certificate) keys.getCertificate(alias)).checkValidity();
                    found = true;
                }
            }
            if (!found) throw new IOException("No TLS private key in " + store);
            var managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            managers.init(keys, password);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(managers.getKeyManagers(), null, null);
            return new TlsListener(port, context);
        } catch (GeneralSecurityException e) {
            throw new IOException("Cannot load TLS identity: " + e.getMessage(), e);
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    SSLServerSocket socket() throws IOException {
        var socket = (SSLServerSocket) context.getServerSocketFactory().createServerSocket();
        socket.setEnabledProtocols(new String[]{"TLSv1.3", "TLSv1.2"});
        return socket;
    }
}
