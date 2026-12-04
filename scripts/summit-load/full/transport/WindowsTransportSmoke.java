import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertPathBuilderException;
import java.security.cert.CertPathValidatorException;
import java.security.cert.CertificateException;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;

/**
 * Windows synthetic transport test. Source-file mode is supported on JDK 17.
 *
 * Supply the process properties jdk.net.hosts.file and javax.net.ssl.trustStore
 * with absolute files in the already-created run directory; use a dedicated
 * PKCS12 or JKS truststore with only synthetic CA entries. Set both http and
 * https proxyHost to 127.0.0.1 and their proxyPort to the high argument port.
 * Set java.net.useSystemProxies=false. Keep JDK hostname verification and SNI.
 *
 * java [process -D options] WindowsTransportSmoke.java --execute good RUN_DIR PORT
 * java [process -D options] WindowsTransportSmoke.java --execute bad-cert RUN_DIR PORT
 * java [process -D options] WindowsTransportSmoke.java --execute proxy-down RUN_DIR PORT
 *
 * The first two modes expect a hosts file mapping exactly api.kie.ai,
 * api.acemusic.ai, and media.summit.invalid to 203.0.113.1. The last mode
 * uses its own hosts file also mapping connect-direct-probe.summit.invalid
 * to 127.0.0.1 so a local counter can detect a direct fallback.
 *
 * The good stub exposes GET /__qf_transport_smoke with HTTP 204 and one each
 * X-QF-Smoke-Host and X-QF-Smoke-SNI reflecting its observed HTTP host name
 * and TLS SNI. The bad-cert stage keeps the tunnel reachable, but uses an
 * unrelated synthetic trust anchor or a trusted certificate with the wrong SAN
 * on the media route. The proxy-down stage runs after the proxy is shut down.
 */
public final class WindowsTransportSmoke {
    private static final List<String> ALLOWED = List.of(
            "api.kie.ai", "api.acemusic.ai", "media.summit.invalid");
    private static final String MEDIA = "media.summit.invalid";
    private static final String DENIED = "blocked.summit.invalid";
    private static final String DIRECT_PROBE = "connect-direct-probe.summit.invalid";
    private static final String DOCUMENTATION_IP = "203.0.113.1";
    private static final String LOOPBACK = "127.0.0.1";
    private static final String PATH = "/__qf_transport_smoke";
    private static final Duration TIMEOUT = Duration.ofSeconds(3);

    private record Reply(int status, List<String> hosts, List<String> names) {}

    @FunctionalInterface
    private interface Transport {
        Reply get(URI uri) throws IOException, InterruptedException;
    }

    private static final class ProbeFailure extends RuntimeException {
        ProbeFailure(String fixedCode) { super(fixedCode); }
    }

    private static void require(boolean condition, String fixedCode) {
        if (!condition) throw new ProbeFailure(fixedCode);
    }

    private static URI uri(String hostname, int port) {
        return URI.create("https://" + hostname + ":" + port + PATH);
    }

    private static Path runFile(Path run, String property, long maximumBytes) throws IOException {
        String input = System.getProperty(property, "");
        require(!input.isBlank(), "missing_process_file");
        Path source = Path.of(input);
        require(source.isAbsolute(), "non_absolute_process_file");
        Path real = source.toRealPath();
        require(real.startsWith(run) && Files.isRegularFile(real)
                && Files.size(real) > 0 && Files.size(real) <= maximumBytes, "invalid_run_file");
        return real;
    }

    private static void requireResolution(String host, String address) throws IOException {
        InetAddress[] found = InetAddress.getAllByName(host);
        require(found.length == 1 && address.equals(found[0].getHostAddress()), "unexpected_resolution");
    }

    private static void checkHosts(Path path, boolean traceDirect) throws IOException {
        Map<String, String> expected = new HashMap<>();
        for (String host : ALLOWED) expected.put(host, DOCUMENTATION_IP);
        if (traceDirect) expected.put(DIRECT_PROBE, LOOPBACK);
        Map<String, String> parsed = new HashMap<>();
        for (String line : Files.readAllLines(path, StandardCharsets.US_ASCII)) {
            String text = line.split("#", 2)[0].strip();
            if (text.isEmpty()) continue;
            String[] words = text.split("\\s+");
            require(words.length >= 2, "invalid_hosts_line");
            for (int i = 1; i < words.length; i++) {
                require(parsed.putIfAbsent(words[i], words[0]) == null, "duplicate_hosts_entry");
            }
        }
        require(parsed.equals(expected), "unapproved_hosts_map");
        for (var mapping : expected.entrySet()) requireResolution(mapping.getKey(), mapping.getValue());
        try {
            InetAddress.getAllByName(DENIED);
            throw new ProbeFailure("unknown_name_resolved");
        } catch (UnknownHostException correct) {
            // The declared hosts-file resolver has no entry for this synthetic name.
        }
    }

    private static void checkTruststore(Path path) throws Exception {
        String type = System.getProperty("javax.net.ssl.trustStoreType", "");
        require(type.equals("PKCS12") || type.equals("JKS"), "invalid_truststore_type");
        String password = System.getProperty("javax.net.ssl.trustStorePassword");
        require(password != null && !password.isBlank(), "missing_fixture_truststore_password");
        KeyStore store = KeyStore.getInstance(type);
        char[] pass = password.toCharArray();
        try (InputStream in = Files.newInputStream(path)) {
            store.load(in, pass);
        } finally {
            java.util.Arrays.fill(pass, '\0');
        }
        require(store.size() > 0, "empty_fixture_truststore");
        for (var names = store.aliases(); names.hasMoreElements();) {
            String name = names.nextElement();
            require(store.isCertificateEntry(name), "non_certificate_truststore_entry");
        }
    }

    private static void requireProxied(URI url, int port) {
        List<Proxy> choices = ProxySelector.getDefault().select(url);
        require(choices.size() == 1 && choices.get(0).type() == Proxy.Type.HTTP
                && choices.get(0).address() instanceof InetSocketAddress tcp
                && LOOPBACK.equals(tcp.getHostString()) && tcp.getPort() == port, "unexpected_proxy_selection");
    }

    private static void checkProcess(Path run, int proxy, boolean traceDirect) throws Exception {
        require(Runtime.version().feature() == 17, "jdk17_required");
        require(System.getProperty("os.name", "").startsWith("Windows"), "windows_required");
        for (String scheme : List.of("http", "https")) {
            require(LOOPBACK.equals(System.getProperty(scheme + ".proxyHost"))
                    && Integer.toString(proxy).equals(System.getProperty(scheme + ".proxyPort")),
                    "invalid_loopback_proxy_properties");
        }
        require("false".equals(System.getProperty("java.net.useSystemProxies", "false")), "system_proxy_disallowed");
        require("false".equalsIgnoreCase(System.getProperty("jdk.internal.httpclient.disableHostnameVerification", "false")),
                "hostname_verification_required");
        require("true".equalsIgnoreCase(System.getProperty("jsse.enableSNIExtension", "true")), "sni_required");
        checkHosts(runFile(run, "jdk.net.hosts.file", 8192), traceDirect);
        checkTruststore(runFile(run, "javax.net.ssl.trustStore", 1024 * 1024));
        for (String host : ALLOWED) requireProxied(uri(host, 443), proxy);
        requireProxied(uri(DENIED, 443), proxy);
    }

    private static Transport modern(HttpClient client) {
        return target -> {
            var request = HttpRequest.newBuilder(target).timeout(TIMEOUT).GET().build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream ignored = response.body()) {
                return new Reply(response.statusCode(), response.headers().allValues("X-QF-Smoke-Host"),
                        response.headers().allValues("X-QF-Smoke-SNI"));
            }
        };
    }

    private static List<String> values(HttpsURLConnection connection, String wanted) {
        return connection.getHeaderFields().entrySet().stream()
                .filter(field -> wanted.equalsIgnoreCase(field.getKey()))
                .flatMap(field -> field.getValue().stream()).toList();
    }

    private static Reply legacy(URI url) throws IOException {
        var connection = (HttpsURLConnection) url.toURL().openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout((int) TIMEOUT.toMillis());
        connection.setReadTimeout((int) TIMEOUT.toMillis());
        connection.setUseCaches(false);
        connection.setRequestMethod("GET");
        try {
            return new Reply(connection.getResponseCode(), values(connection, "X-QF-Smoke-Host"),
                    values(connection, "X-QF-Smoke-SNI"));
        } finally {
            connection.disconnect();
        }
    }

    private static boolean causedBy(Throwable error, Class<? extends Throwable> type) {
        for (int depth = 0; error != null && depth < 12; depth++, error = error.getCause())
            if (type.isInstance(error)) return true;
        return false;
    }

    private static boolean deniedConnect(Throwable error) {
        for (int depth = 0; error != null && depth < 12; depth++, error = error.getCause()) {
            if (error.getMessage() == null) continue;
            String message = error.getMessage().toLowerCase(Locale.ROOT);
            if (message.contains("403") && (message.contains("tunnel") || message.contains("proxy"))) return true;
        }
        return false;
    }

    private static IOException rejected(Transport transport, URI url) throws InterruptedException {
        try {
            transport.get(url);
        } catch (IOException error) {
            return error;
        }
        throw new ProbeFailure("unexpected_successful_exchange");
    }

    private static void good(List<Transport> transports) throws Exception {
        for (Transport transport : transports) {
            for (String host : ALLOWED) {
                var reply = transport.get(uri(host, 443));
                require(reply.status() == 204 && reply.hosts().equals(List.of(host))
                        && reply.names().equals(List.of(host)), "good_tls_host_or_sni_failed");
            }
            require(deniedConnect(rejected(transport, uri(DENIED, 443))), "unknown_connect_not_denied");
        }
        System.out.println("{\"stage\":\"good\",\"tlsHostAndSniPassed\":6,\"unknownConnectDenied\":2,"
                + "\"kernelEgressIsolation\":false}");
    }

    private static void badCert(List<Transport> transports) throws Exception {
        for (Transport transport : transports) {
            var failure = rejected(transport, uri(MEDIA, 443));
            require(causedBy(failure, SSLHandshakeException.class)
                    && (causedBy(failure, CertificateException.class)
                        || causedBy(failure, CertPathBuilderException.class)
                        || causedBy(failure, CertPathValidatorException.class)), "wrong_certificate_not_rejected");
        }
        System.out.println("{\"stage\":\"bad-cert\",\"certificateRejected\":2,\"kernelEgressIsolation\":false}");
    }

    private static InetAddress loopback() throws UnknownHostException {
        return InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
    }

    private static void requireProxyStopped(int proxy) throws IOException {
        try (var marker = new Socket()) {
            try {
                marker.connect(new InetSocketAddress(loopback(), proxy), 500);
            } catch (ConnectException refused) {
                return;
            }
        }
        throw new ProbeFailure("proxy_port_not_closed");
    }

    private static void proxyDown(List<Transport> transports, int proxy) throws Exception {
        requireProxyStopped(proxy);
        try (var counter = new ServerSocket()) {
            counter.setReuseAddress(false);
            counter.bind(new InetSocketAddress(loopback(), 0), 8);
            counter.setSoTimeout(500);
            require(counter.getLocalPort() != proxy, "counter_socket_port_collision");
            // Positive control proves the local listener can observe a direct TCP connection.
            try (var control = new Socket()) {
                control.connect(counter.getLocalSocketAddress(), 500);
                try (var accepted = counter.accept()) {
                    require(accepted.getInetAddress().isLoopbackAddress(), "counter_positive_control_failed");
                }
            }
            URI synthetic = uri(DIRECT_PROBE, counter.getLocalPort());
            requireProxied(synthetic, proxy);
            for (Transport transport : transports) {
                var failure = rejected(transport, synthetic);
                require(causedBy(failure, ConnectException.class), "expected_refused_proxy");
            }
            try (var unexpected = counter.accept()) {
                throw new ProbeFailure("direct_tcp_fallback_observed");
            } catch (SocketTimeoutException noDirectConnection) {
                // The entire negative window used a reachable synthetic loopback target.
            }
        }
        requireProxyStopped(proxy);
        System.out.println("{\"stage\":\"proxy-down\",\"proxyRefusals\":2,\"counterPositiveControl\":1,"
                + "\"directTcpConnections\":0,\"kernelEgressIsolation\":false}");
    }

    private static void execute(String[] args) throws Exception {
        require(args.length == 4 && args[0].equals("--execute"), "explicit_mode_required");
        String stage = args[1];
        require(List.of("good", "bad-cert", "proxy-down").contains(stage), "unknown_mode");
        Path run = Path.of(args[2]).toRealPath();
        require(Files.isDirectory(run), "run_directory_required");
        require(args[3].matches("[0-9]{5}"), "high_proxy_port_required");
        int proxy = Integer.parseInt(args[3]);
        require(proxy >= 49152 && proxy <= 65535, "high_proxy_port_required");
        checkProcess(run, proxy, stage.equals("proxy-down"));

        var parameters = new SSLParameters();
        parameters.setEndpointIdentificationAlgorithm("HTTPS");
        var client = HttpClient.newBuilder().connectTimeout(TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER).version(HttpClient.Version.HTTP_1_1)
                .sslParameters(parameters).build();
        List<Transport> transports = List.of(modern(client), WindowsTransportSmoke::legacy);
        switch (stage) {
            case "good" -> good(transports);
            case "bad-cert" -> badCert(transports);
            case "proxy-down" -> proxyDown(transports, proxy);
            default -> throw new ProbeFailure("unknown_mode");
        }
    }

    public static void main(String[] args) {
        if (args.length == 0) {
            System.out.println("{\"mode\":\"plan\",\"kernelEgressIsolation\":false}");
            return;
        }
        try {
            execute(args);
        } catch (Exception failure) {
            String safeCode = failure instanceof ProbeFailure ? failure.getMessage()
                    : failure.getClass().getSimpleName();
            System.err.println("{\"passed\":false,\"reason\":\"" + safeCode
                    + "\",\"kernelEgressIsolation\":false}");
            System.exit(2);
        }
    }
}