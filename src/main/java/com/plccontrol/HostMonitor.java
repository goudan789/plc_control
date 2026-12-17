package com.plccontrol;

import org.springframework.http.HttpHeaders;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.Locale;
import java.util.Scanner;
import java.util.concurrent.atomic.AtomicReference;

final class HostMonitor {
    static void run(boolean simulateSamples) {
        String token = System.getenv("INGEST_TOKEN");
        if (token == null || token.isBlank()) throw new IllegalArgumentException("Set INGEST_TOKEN first");
        String port = System.getenv().getOrDefault("PORT", "8080");
        RestClient client = RestClient.builder().baseUrl("http://127.0.0.1:" + port + "/api/v1/ingest")
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + token.strip()).build();
        var startup = Map.of("startupId", UUID.randomUUID(), "startedAt", Instant.now().toString());
        var session = client.post().uri("/sessions").body(startup).retrieve().body(Ingest.Opened.class);
        UUID sessionId = UUID.fromString(session.sessionId());
        long sequence = 1;
        var samples = simulateSamples ? new SampleSimulator() : null;
        while (!Thread.currentThread().isInterrupted()) {
            try {
                Instant sentAt = Instant.now();
                var pulse = new HashMap<String,Object>();
                pulse.put("sessionId", sessionId);
                pulse.put("seq", sequence++);
                pulse.put("sentAt", sentAt.toString());
                var progress = samples == null ? null : samples.next(sentAt);
                if (progress != null) {
                    pulse.put("progress", Map.of("sampleSeq", progress.sampleSeq(),
                            "sampledAt", progress.sampledAt().toString(), "kind", progress.kind().name()));
                }
                var receipt = client.post().uri("/heartbeats").body(pulse).retrieve().body(Ingest.Receipt.class);
                System.out.println(receipt.serverTime() + " " + receipt.heartbeatResult() + " / " + receipt.progressResult());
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

    private static final class SampleSimulator {
        private final AtomicReference<String> mode = new AtomicReference<>("live");
        private Ingest.Progress latest;

        SampleSimulator() {
            System.out.println("Enter live, freeze, or backfill to switch sampling. Heartbeats continue in every mode.");
            var input = new Thread(() -> {
                try (var lines = new Scanner(System.in)) {
                    while (lines.hasNextLine()) {
                        String command = lines.nextLine().strip().toLowerCase(Locale.ROOT);
                        switch (command) {
                            case "live", "freeze", "backfill" -> mode.set(command);
                            default -> System.out.println("Use live, freeze, or backfill.");
                        }
                    }
                }
            }, "sampling-console");
            input.setDaemon(true);
            input.start();
        }

        Ingest.Progress next(Instant sentAt) {
            return switch (mode.get()) {
                case "freeze" -> latest;
                case "backfill" -> new Ingest.Progress(1, sentAt.minusSeconds(60), Ingest.SampleKind.BACKFILL);
                default -> {
                    latest = new Ingest.Progress(latest == null ? 1 : latest.sampleSeq() + 1, sentAt, Ingest.SampleKind.LIVE);
                    yield latest;
                }
            };
        }
    }
}
