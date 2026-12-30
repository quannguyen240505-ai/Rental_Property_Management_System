package com.rental.rental.security;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeout;

class AuthIntrospectionClientTest {
    @Test
    void unresponsiveAuthFailsWithinReadTimeout() throws Exception {
        var release = new CountDownLatch(1);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/auth/introspect", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                try {
                    if (release.await(12, TimeUnit.SECONDS)) {
                        exchange.sendResponseHeaders(503, -1);
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        server.start();
        try {
            var client = new AuthIntrospectionClient();
            ReflectionTestUtils.setField(client, "introspectUrl",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/internal/auth/introspect");
            ReflectionTestUtils.setField(client, "serviceKey", "fixture");
            assertTimeout(Duration.ofSeconds(9), () ->
                    assertThrows(AuthIntrospectionClient.AuthServiceUnavailableException.class,
                            () -> client.introspect("user-fixture")));
        } finally {
            release.countDown();
            server.stop(0);
        }
    }
}
