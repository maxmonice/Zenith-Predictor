package com.zenith.ingestion.provider;

import org.junit.jupiter.api.Test;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.net.ServerSocket;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HttpTimeoutConfigTest {

    @Test
    void readTimeoutFiresAgainstHostThatNeverResponds() throws Exception {
        try (ServerSocket silent = new ServerSocket(0)) { // accepts via backlog, never answers
            RestClient c = RestClient.builder().requestFactory(
                    HttpTimeoutConfig.factory(Duration.ofSeconds(2), Duration.ofMillis(500))).build();
            long t0 = System.nanoTime();
            assertThrows(ResourceAccessException.class,
                    () -> c.get().uri("http://127.0.0.1:" + silent.getLocalPort() + "/").retrieve().body(String.class));
            assertTrue(Duration.ofNanos(System.nanoTime() - t0).toSeconds() < 5);
        }
    }
}
