package com.plccontrol;

import org.springframework.http.HttpHeaders;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

final class HostMonitor {
    static void run() {
        String token = System.getenv("INGEST_TOKEN");
        if (token == null || token.isBlank()) throw new IllegalArgumentException("Set INGEST_TOKEN first");
        String port = System.getenv().getOrDefault("PORT", "8080");
        RestClient client = RestClient.builder().baseUrl("http://127.0.0.1:" + port + "/api/v1/ingest")
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + token.strip()).build();
        var startup = Map.of("startupId", UUID.randomUUID(), "startedAt", Instant.now().toString());
        var session = client.post().uri("/sessions").body(startup).retrieve().body(Ingest.Opened.class);
        UUID sessionId = UUID.fromString(session.sessionId());
        long sequence = 1;
        while (!Thread.currentThread().isInterrupted()) {
            try {
                var pulse = Map.of("sessionId", sessionId, "seq", sequence++, "sentAt", Instant.now().toString());
                var receipt = client.post().uri("/heartbeats").body(pulse).retrieve().body(Ingest.Receipt.class);
                System.out.println(receipt.serverTime() + " " + receipt.heartbeatResult());
            } catch (RestClientException exception) {
                if (exception instanceof RestClientResponseException response && response.getStatusCode().is4xxClientError()) {
                    System.err.println("Heartbeat rejected: " + response.getStatusCode());
                    return;
                }
                System.err.println("Service unavailable. Retrying next heartbeat.");
            }
            try {
                Thread.sleep(session.heartbeatIntervalSeconds() * 1000L);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
