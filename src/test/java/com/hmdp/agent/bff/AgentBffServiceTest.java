package com.hmdp.agent.bff;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdp.internal.auth.DelegationTokenService;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class AgentBffServiceTest {

    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void forwardsDelegationSignatureAndStreamsEvents() throws Exception {
        AtomicReference<com.sun.net.httpserver.Headers> captured = new AtomicReference<>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/stream", exchange -> {
            captured.set(exchange.getRequestHeaders());
            drain(exchange);
            writeSse(exchange, "event: meta\ndata: {\"traceId\":\"t-1\"}\n\n"
                    + "event: done\ndata: {\"messageId\":\"m-1\"}\n\n");
        });
        server.start();

        AgentBffService service = service("secret", port());
        List<AgentStreamEvent> events = service.streamChat(1L, "s-1", "delegation-token", "trace-1",
                java.util.Collections.singletonMap("message", "hi"))
                .collectList().block(Duration.ofSeconds(10));

        assertNotNull(events);
        assertEquals(2, events.size());
        assertEquals("meta", events.get(0).getEvent());
        assertEquals("done", events.get(1).getEvent());
        assertTrue(events.get(1).isTerminal());

        com.sun.net.httpserver.Headers headers = captured.get();
        assertEquals("Bearer delegation-token", headers.getFirst("Authorization"));
        assertEquals("trace-1", headers.getFirst("X-Trace-Id"));
        assertEquals("s-1", headers.getFirst("X-Session-Id"));
        assertEquals("1", headers.getFirst("X-User-Id"));
        assertEquals(64, headers.getFirst(InternalHmacSigner.HEADER_SIGNATURE).length());
        assertNotNull(headers.getFirst(InternalHmacSigner.HEADER_TIMESTAMP));
        assertNotNull(headers.getFirst(InternalHmacSigner.HEADER_NONCE));
    }

    @Test
    void python5xxMapsToAgentUnavailable() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/stream", exchange -> {
            drain(exchange);
            byte[] body = "boom".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(503, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();

        AgentCallException error = assertThrows(AgentCallException.class, () ->
                service("secret", port()).streamChat(1L, "s", "token", "t", java.util.Collections.singletonMap("message", "hi"))
                        .blockLast(Duration.ofSeconds(10)));
        assertEquals("AGENT_UNAVAILABLE", error.getCode());
        assertEquals(503, error.getHttpStatus());
        assertTrue(error.isRetryable());
    }

    @Test
    void unreachablePythonFailsFast() throws Exception {
        int freePort;
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0)) {
            freePort = socket.getLocalPort();
        }
        AgentBffService service = service("secret", freePort);
        AgentCallException error = assertThrows(AgentCallException.class, () ->
                service.streamChat(1L, "s", "token", "t", java.util.Collections.singletonMap("message", "hi"))
                        .blockLast(Duration.ofSeconds(10)));
        assertEquals("AGENT_UNAVAILABLE", error.getCode());
        assertEquals(503, error.getHttpStatus());
    }

    @Test
    void missingInternalTokenFailsBeforeNetworkCall() {
        AgentCallException error = assertThrows(AgentCallException.class, () ->
                service("", 8090).streamChat(1L, "s", "token", "t", java.util.Collections.singletonMap("message", "hi"))
                        .blockLast(Duration.ofSeconds(2)));
        assertEquals("AGENT_UNAVAILABLE", error.getCode());
    }

    @Test
    void subscriberCancelDoesNotThrow() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/stream", exchange -> {
            drain(exchange);
            writeSse(exchange, "event: delta\ndata: {\"text\":\"a\"}\n\n"
                    + "event: delta\ndata: {\"text\":\"b\"}\n\n");
        });
        server.start();

        List<AgentStreamEvent> first = service("secret", port())
                .streamChat(1L, "s", "token", "t", java.util.Collections.singletonMap("message", "hi"))
                .take(1)
                .collectList()
                .block(Duration.ofSeconds(10));
        assertNotNull(first);
        assertEquals(1, first.size());
        assertEquals("delta", first.get(0).getEvent());
    }

    @Test
    void healthProbeReportsUnavailableWhenPythonDown() throws Exception {
        int freePort;
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0)) {
            freePort = socket.getLocalPort();
        }
        assertTrue(!service("secret", freePort).isHealthy());
    }

    @Test
    void healthProbeSucceedsAgainstMockServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/health", exchange -> {
            byte[] body = "{\"status\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        assertTrue(service("secret", port()).isHealthy());
    }

    private AgentBffService service(String token, int port) {
        AgentBffService service = new AgentBffService();
        ReflectionTestUtils.setField(service, "baseUrl", "http://127.0.0.1:" + port);
        ReflectionTestUtils.setField(service, "internalToken", token);
        ReflectionTestUtils.setField(service, "connectTimeoutMs", 500);
        ReflectionTestUtils.setField(service, "chatPath", "/v1/chat/stream");
        ReflectionTestUtils.setField(service, "chatTimeoutSeconds", 10L);
        ReflectionTestUtils.setField(service, "objectMapper", new ObjectMapper());
        ReflectionTestUtils.setField(service, "delegationTokenService",
                mock(DelegationTokenService.class));
        service.init();
        return service;
    }

    private int port() {
        return server.getAddress().getPort();
    }

    private void drain(HttpExchange exchange) throws java.io.IOException {
        byte[] buffer = new byte[256];
        while (exchange.getRequestBody().read(buffer) != -1) {
            // discard request body
        }
    }

    private void writeSse(HttpExchange exchange, String payload) throws java.io.IOException {
        byte[] body = payload.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
            out.flush();
        }
    }
}
