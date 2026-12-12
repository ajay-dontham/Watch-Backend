package com.watchparty.backend.service;

import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/** An exchange with an outside service never outlasts its deadline, nor reads more than allowed. */
class BoundedHttpTest {

    private HttpServer server;
    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/fine", exchange -> {
            byte[] body = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Retry-After", "30");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        // Headers at once, then the body a trickle that never ends
        server.createContext("/stalls", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                for (int i = 0; i < 100; i++) {
                    out.write('x');
                    out.flush();
                    Thread.sleep(200);
                }
            } catch (InterruptedException | IOException e) {
                // the client went away
            }
        });
        server.createContext("/huge", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                byte[] chunk = new byte[64 * 1024];
                for (int i = 0; i < 64; i++) {
                    out.write(chunk);
                }
            } catch (IOException e) {
                // the client stopped reading
            }
        });
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private HttpRequest get(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path)).build();
    }

    @Test
    void readsAnAnswerWithItsStatusHeadersAndBody() {
        Optional<BoundedHttp.Answer> answer = BoundedHttp.exchange(http, get("/fine"), 1024, Duration.ofSeconds(5));

        assertThat(answer).isPresent();
        assertThat(answer.get().status()).isEqualTo(200);
        assertThat(answer.get().headers().firstValue("Retry-After")).contains("30");
        assertThat(new String(answer.get().body(), StandardCharsets.UTF_8)).isEqualTo("{\"ok\":true}");
    }

    @Test
    void aBodyThatNeverEndsIsGivenUpAtTheDeadline() {
        long started = System.nanoTime();

        Optional<BoundedHttp.Answer> answer = BoundedHttp.exchange(http, get("/stalls"), 1024, Duration.ofMillis(800));

        assertThat(answer).isEmpty();
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(3));
    }

    @Test
    void aBodyLargerThanAllowedIsGivenUp() {
        Optional<BoundedHttp.Answer> answer = BoundedHttp.exchange(http, get("/huge"), 64 * 1024, Duration.ofSeconds(5));

        assertThat(answer).isEmpty();
    }
}
