import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URL;
import java.security.KeyStore;

/** Test only: https://127.0.0.1:8443 (a test certificate) in front of the local MBSI server on 8799, as Render puts https in front of the real one. */
public class TlsProxy {
    public static void main(String[] a) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (FileInputStream in = new FileInputStream(a[0])) {
            ks.load(in, a[1].toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance("SunX509");
        kmf.init(ks, a[1].toCharArray());
        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(kmf.getKeyManagers(), null, null);
        HttpsServer server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 8443), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(ssl));
        server.createContext("/", ex -> {
            String query = ex.getRequestURI().getRawQuery();
            URL url = new URL("http://127.0.0.1:8799" + ex.getRequestURI().getRawPath() + (query == null ? "" : "?" + query));
            HttpURLConnection c = (HttpURLConnection) url.openConnection();
            c.setRequestMethod(ex.getRequestMethod());
            String type = ex.getRequestHeaders().getFirst("Content-Type");
            if (type != null) c.setRequestProperty("Content-Type", type);
            if ("POST".equals(ex.getRequestMethod())) {
                c.setDoOutput(true);
                try (InputStream in = ex.getRequestBody(); OutputStream out = c.getOutputStream()) {
                    in.transferTo(out);
                }
            }
            int code = c.getResponseCode();
            byte[] body;
            try (InputStream in = code < 400 ? c.getInputStream() : c.getErrorStream()) {
                body = in == null ? new byte[0] : in.readAllBytes();
            }
            String ctype = c.getContentType();
            if (ctype != null) ex.getResponseHeaders().set("Content-Type", ctype);
            ex.sendResponseHeaders(code, body.length == 0 ? -1 : body.length);
            if (body.length > 0) {
                try (OutputStream out = ex.getResponseBody()) {
                    out.write(body);
                }
            }
            ex.close();
        });
        server.start();
        System.out.println("TLS proxy on https://127.0.0.1:8443");
    }
}
