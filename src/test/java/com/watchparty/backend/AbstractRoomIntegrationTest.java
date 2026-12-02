package com.watchparty.backend;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.messaging.converter.JacksonJsonMessageConverter;
import org.springframework.messaging.simp.stomp.StompFrameHandler;
import org.springframework.messaging.simp.stomp.StompHeaders;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.stomp.StompSessionHandlerAdapter;
import org.springframework.web.client.RestClient;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;

import java.lang.reflect.Type;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * Helpers for end-to-end tests that drive the running application like real clients do:
 * REST calls plus STOMP-over-WebSocket connections. Subclasses start the app on a random port
 * and must use their own Redis database, so they never touch dev data, a locally running copy
 * of the app, or each other.
 */
abstract class AbstractRoomIntegrationTest {

    protected static final Duration EVENT_TIMEOUT = Duration.ofSeconds(6);
    private static final ParameterizedTypeReference<Map<String, Object>> JSON = new ParameterizedTypeReference<>() {
    };

    protected record Guest(String token, String id) {
    }

    @Value("${local.server.port}")
    protected int port;

    protected RestClient http;
    private WebSocketStompClient stompClient;
    private final List<StompSession> openSessions = new ArrayList<>();

    @BeforeEach
    void setUpClients() {
        http = RestClient.builder()
                .baseUrl("http://localhost:" + port)
                .requestFactory(new JdkClientHttpRequestFactory())
                .build();
        stompClient = new WebSocketStompClient(new StandardWebSocketClient());
        stompClient.setMessageConverter(new JacksonJsonMessageConverter());
        stompClient.setDefaultHeartbeat(new long[] {0, 0});
    }

    @AfterEach
    void closeSessions() {
        openSessions.stream().filter(StompSession::isConnected).forEach(StompSession::disconnect);
    }

    // ---- REST ---------------------------------------------------------------------------

    protected Guest guest(String displayName) {
        Map<String, Object> response = post("/api/auth/guest", null, Map.of("displayName", displayName));
        return new Guest((String) response.get("accessToken"), (String) response.get("guestId"));
    }

    protected String guestToken(String displayName) {
        return guest(displayName).token();
    }

    protected String createRoom(String token) {
        return createRoom(token, Map.of("name", "Test room"));
    }

    protected String createRoom(String token, Map<String, Object> request) {
        return (String) post("/api/rooms", token, request).get("code");
    }

    protected Map<String, Object> joinRoom(String token, String code) {
        return post("/api/rooms/" + code + "/join", token, null);
    }

    protected void leaveRoom(String token, String code) {
        http.post().uri("/api/rooms/" + code + "/leave").header("Authorization", "Bearer " + token)
                .retrieve().toBodilessEntity();
    }

    protected Map<String, Object> getRoom(String token, String code) {
        return http.get().uri("/api/rooms/" + code).header("Authorization", "Bearer " + token).retrieve().body(JSON);
    }

    protected HttpStatusCode roomStatus(String token, String code) {
        return exchange(HttpMethod.GET, "/api/rooms/" + code, token, null).getStatusCode();
    }

    protected Map<String, Object> post(String path, String token, Object body) {
        return send(HttpMethod.POST, path, token, body).retrieve().body(JSON);
    }

    protected Map<String, Object> put(String path, String token, Object body) {
        return send(HttpMethod.PUT, path, token, body).retrieve().body(JSON);
    }

    /** Performs a request and returns the response whatever its status (no exception on 4xx/5xx). */
    protected ResponseEntity<Void> exchange(HttpMethod method, String path, String token, Object body) {
        return send(method, path, token, body).retrieve()
                .onStatus(status -> true, (request, response) -> { })
                .toBodilessEntity();
    }

    private RestClient.RequestBodySpec send(HttpMethod method, String path, String token, Object body) {
        RestClient.RequestBodySpec request = http.method(method).uri(path);
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).body(body);
        }
        return request;
    }

    // ---- WebSocket ----------------------------------------------------------------------

    protected StompSession connect(String token, String code) throws Exception {
        StompHeaders headers = new StompHeaders();
        if (token != null) {
            headers.add("Authorization", "Bearer " + token);
        }
        headers.add("room", code);

        StompSession session = stompClient
                .connectAsync("ws://localhost:" + port + "/ws", new WebSocketHttpHeaders(), headers,
                        new StompSessionHandlerAdapter() { })
                .get(5, TimeUnit.SECONDS);
        openSessions.add(session);
        return session;
    }

    /** Subscribes to the room's event topic. */
    protected BlockingQueue<Map<String, Object>> subscribeRoomEvents(StompSession session, String code)
            throws InterruptedException {
        return subscribeJson(session, "/topic/rooms/" + code);
    }

    /** Subscribes to a destination whose messages are JSON objects. */
    protected BlockingQueue<Map<String, Object>> subscribeJson(StompSession session, String destination)
            throws InterruptedException {
        return subscribe(session, destination, Map.class);
    }

    /** Subscribes to a destination whose messages are JSON arrays of objects. */
    protected BlockingQueue<List<Map<String, Object>>> subscribeJsonList(StompSession session, String destination)
            throws InterruptedException {
        return subscribe(session, destination, List.class);
    }

    private <T> BlockingQueue<T> subscribe(StompSession session, String destination, Class<?> payloadType)
            throws InterruptedException {
        BlockingQueue<T> messages = new LinkedBlockingQueue<>();
        session.subscribe(destination, new StompFrameHandler() {
            @Override
            public Type getPayloadType(StompHeaders headers) {
                return payloadType;
            }

            @Override
            @SuppressWarnings("unchecked")
            public void handleFrame(StompHeaders headers, Object payload) {
                messages.add((T) payload);
            }
        });
        Thread.sleep(200); // let the broker register the subscription before messages are triggered
        return messages;
    }

    /** The next message on a subscription. */
    protected static <T> T await(BlockingQueue<T> messages) throws InterruptedException {
        T message = messages.poll(EVENT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        assertThat(message).as("a message within " + EVENT_TIMEOUT).isNotNull();
        return message;
    }

    /** The next message with the given {@code type}, skipping others. */
    protected static Map<String, Object> awaitEvent(BlockingQueue<Map<String, Object>> events, String type)
            throws InterruptedException {
        long deadline = System.nanoTime() + EVENT_TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            Map<String, Object> event = events.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            if (event != null && type.equals(event.get("type"))) {
                return event;
            }
        }
        return fail("Expected a " + type + " event within " + EVENT_TIMEOUT);
    }

    protected static void assertNoEvent(BlockingQueue<Map<String, Object>> events, String type, Duration period)
            throws InterruptedException {
        long deadline = System.nanoTime() + period.toNanos();
        while (System.nanoTime() < deadline) {
            Map<String, Object> event = events.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            if (event != null && type.equals(event.get("type"))) {
                fail("Did not expect a " + type + " event, got " + event);
            }
        }
    }

    protected static void assertNoMessage(BlockingQueue<?> messages, Duration period) throws InterruptedException {
        Object message = messages.poll(period.toMillis(), TimeUnit.MILLISECONDS);
        assertThat(message).as("no message within " + period).isNull();
    }

    /** Waits until the server has closed the connection. */
    protected static void awaitDisconnected(StompSession session) throws InterruptedException {
        long deadline = System.nanoTime() + EVENT_TIMEOUT.toNanos();
        while (session.isConnected() && System.nanoTime() < deadline) {
            Thread.sleep(100);
        }
        assertThat(session.isConnected()).as("server closed the connection").isFalse();
    }
}
