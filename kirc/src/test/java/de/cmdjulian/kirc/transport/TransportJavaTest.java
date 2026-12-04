package de.cmdjulian.kirc.transport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import de.cmdjulian.kirc.model.Registry;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The transport API must be usable from Java without Kotlin specifics. */
class TransportJavaTest {
    @Test
    void buildTransports() {
        RegistryHosts hosts = RegistryHosts.builder()
                .insecure("myregistry:5000")
                .insecure(new Registry("other.example"))
                .endpoint("docker.io", URI.create("https://mirror.example"))
                .build();
        assertThat(hosts.isInsecure(new Registry("myregistry:5000"))).isTrue();
        assertThat(hosts.endpoints(Registry.DOCKER_HUB)).containsExactly(URI.create("https://mirror.example"));
        assertThat(RegistryHosts.DEFAULT.endpoints(new Registry("ghcr.io"))).containsExactly(URI.create("https://ghcr.io"));

        try (JdkHttpTransport transport = JdkHttpTransport.builder()
                .clients(2)
                .connectTimeout(Duration.ofSeconds(5))
                .connectTimeout(null)
                .insecureRegistries(hosts)
                .proxy(ProxySelector.of(new InetSocketAddress("127.0.0.1", 3128)))
                .proxyCredentials("user", "secret".toCharArray())
                .build()) {
            assertThat(transport).isInstanceOf(HttpTransport.class);
        }
        try (HttpTransport transport = JdkHttpTransport.builder().insecureSkipTlsVerify(true).build()) {
            assertThat(transport).isNotNull();
        }
        JdkHttpTransport.create().close();
    }

    @Test
    void requestsHeadersAndBodies(@TempDir Path dir) throws IOException {
        Headers headers = Headers.builder().add("Accept", "a").add("accept", "b").set("Authorization", "Bearer secret").build();
        assertThat(headers.values("ACCEPT")).containsExactly("a", "b");
        assertThat(headers.get("authorization")).isEqualTo("Bearer secret");
        assertThat(headers.toString()).doesNotContain("secret");
        assertThat(Headers.of("X-A", "1", "X-B", "2").getNames()).containsExactly("X-A", "X-B");
        assertThat(Headers.of(Map.of("X-A", List.of("1", "2"))).values("x-a")).containsExactly("1", "2");
        assertThat(Headers.EMPTY.isEmpty()).isTrue();

        URI uri = URI.create("https://registry.example/v2/?secret=query");
        HttpRequest get = new HttpRequest("GET", uri);
        assertThat(get.getBody()).isSameAs(RequestBody.Empty.INSTANCE).isSameAs(RequestBody.empty());
        assertThat(get.toString()).isEqualTo("GET https://registry.example/v2/");
        assertThat(new HttpRequest("HEAD", uri, headers).getHeaders()).isEqualTo(headers);

        byte[] bytes = "manifest".getBytes(StandardCharsets.UTF_8);
        assertThat(new RequestBody.Bytes(bytes).getContentType()).isNull();
        assertThat(RequestBody.bytes(bytes, "application/json").getLength()).isEqualTo(8L);

        RequestBody stream = new RequestBody.Stream(null, () -> new ByteArrayInputStream(bytes), "application/octet-stream");
        assertThat(stream.getLength()).isNull();
        RequestBody known = RequestBody.stream(8L, () -> new ByteArrayInputStream(bytes));
        assertThat(known.getLength()).isEqualTo(8L);
        try (InputStream in = ((RequestBody.Stream) known).getOpener().open()) {
            assertThat(in.readAllBytes()).isEqualTo(bytes);
        }

        Path file = Files.write(dir.resolve("layer"), bytes);
        assertThat(new RequestBody.File(file).getLength()).isEqualTo(8L);
        assertThat(RequestBody.file(file, "application/octet-stream").getLength()).isEqualTo(8L);
        assertThatThrownBy(() -> RequestBody.file(dir.resolve("missing"))).isInstanceOf(NoSuchFileException.class);

        new HttpRequest("PUT", uri, Headers.EMPTY, stream);
    }

    @Test
    void execute() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("X-Multi", "a");
            exchange.getResponseHeaders().add("X-Multi", "b");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try (HttpTransport transport = JdkHttpTransport.create()) {
            URI uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/echo");
            RequestBody body = RequestBody.stream(null, () -> new ByteArrayInputStream("hello".getBytes(StandardCharsets.UTF_8)));
            try (HttpResponse response = transport.execute(new HttpRequest("POST", uri, Headers.EMPTY, body))) {
                assertThat(response.getStatus()).isEqualTo(200);
                assertThat(response.getHeaders().values("x-multi")).containsExactly("a", "b");
                assertThat(new String(response.getBody().readAllBytes(), StandardCharsets.UTF_8)).isEqualTo("hello");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        } finally {
            server.stop(0);
        }
    }
}
