package com.plccontrol;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.http.*;

import java.util.Map;
import java.util.UUID;
import java.time.Instant;
import java.util.Locale;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"workshop.initial-password=integration-password",
                "spring.datasource.url=jdbc:mysql://127.0.0.1:${MYSQL_PORT:3306}/plc_control_test?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"})
class HostApiTest {

    @Autowired TestRestTemplate client;
    @Autowired Environment environment;

    private JsonNode request(HttpMethod method, String path, String token, Object body, int status) {
        HttpHeaders headers = new HttpHeaders();
        if (token != null) headers.setBearerAuth(token);
        var response = client.exchange("/api/v1" + path, method, new HttpEntity<>(body, headers), JsonNode.class);
        assertThat(response.getStatusCode().value()).as("%s %s", method, path).isEqualTo(status);
        return response.getBody();
    }

    private String login(String username) {
        var body = Map.of("username", username, "password", "integration-password");
        return request(HttpMethod.POST, "/auth/login", null, body, 200).get("accessToken").asText();
    }

    private JsonNode register(String admin, String code) {
        return request(HttpMethod.POST, "/hosts", admin,
                Map.of("code", code, "name", "总装工控机", "lineName", "装配一线"), 201);
    }

    @Test
    void newlyRegisteredHostIsPendingAndVisibleToDutyOperator() {
        String code = "ipc-" + UUID.randomUUID().toString().substring(0, 12);
        var host = register(login("admin"), " " + code + " ");
        assertThat(host.path("code").asText()).isEqualTo(code.toUpperCase(Locale.ROOT));
        assertThat(host.path("ingestToken").asText()).isNotBlank();
        String viewer = login("duty");
        var page = request(HttpMethod.GET, "/hosts?keyword=" + code + "&state=PENDING", viewer, null, 200);
        assertThat(page.path("total").asInt()).isEqualTo(1);
        var row = page.path("items").get(0);
        assertThat(row.path("hostId")).isEqualTo(host.get("hostId"));
        assertThat(row.path("lineName").asText()).isEqualTo("装配一线");
        var detail = request(HttpMethod.GET, "/hosts/" + host.get("hostId").asText(), viewer, null, 200);
        assertThat(detail.path("host").path("state").asText()).isEqualTo("PENDING");
        assertThat(detail.path("host").path("lastHeartbeatAt").isNull()).isTrue();
        assertThat(detail.toString()).doesNotContain("ingestToken");
    }

    @Test
    void registrationEnforcesPermissionsAndUniqueCodes() {
        var code = UUID.randomUUID().toString().substring(0, 12);
        var input = Map.of("code", code, "name", "Test", "lineName", "A");
        request(HttpMethod.POST, "/hosts", login("duty"), input, 403);
        var admin = login("admin");
        register(admin, code.toUpperCase(Locale.ROOT));
        var conflict = request(HttpMethod.POST, "/hosts", admin, input, 409);
        assertThat(conflict.path("code").asText()).isEqualTo("CODE_EXISTS");
    }

    @Test
    void twoServersAcceptTheSameFirstHeartbeatOnlyOnce() throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        try (var other = new SpringApplicationBuilder(Workshop.class).run("--server.port=0",
                "--spring.datasource.url=" + environment.getRequiredProperty("spring.datasource.url"))) {
            int port = ((ServletWebServerApplicationContext) other).getWebServer().getPort();
            var session = connectHost();
            var pulse = Map.of("sessionId", session.id(), "seq", 1, "sentAt", Instant.now());
            var start = new CyclicBarrier(2);
            var attempts = List.of(client.getRootUri(), "http://127.0.0.1:" + port).stream()
                    .map(url -> pool.submit(() -> {
                        start.await(5, TimeUnit.SECONDS);
                        var headers = new HttpHeaders();
                        headers.setBearerAuth(session.token());
                        var reply = client.postForEntity(url + "/api/v1/ingest/heartbeats",
                                new HttpEntity<>(pulse, headers), JsonNode.class);
                        assertThat(reply.getStatusCode().value()).isEqualTo(200);
                        return reply.getBody().get("heartbeatResult").asText();
                    })).toList();
            assertThat(List.of(attempts.get(0).get(15, TimeUnit.SECONDS), attempts.get(1).get(15, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("ACCEPTED", "DUPLICATE");
        } finally {
            pool.shutdownNow();
        }
    }

    private record ConnectedHost(String admin, String hostPath, String token, String id) {}

    private ConnectedHost connectHost() {
        var admin = login("admin");
        var host = register(admin, UUID.randomUUID().toString().substring(0, 12));
        var token = host.get("ingestToken").asText();
        var startup = Map.of("startupId", UUID.randomUUID(), "startedAt", Instant.now());
        var session = request(HttpMethod.POST, "/ingest/sessions", token, startup, 201);
        return new ConnectedHost(admin, "/hosts/" + host.get("hostId").asText(),
                token, session.get("sessionId").asText());
    }

    @Test
    void firstHeartbeatGoesOnlineAndReplayPreservesOriginalTime() {
        var session = connectHost();
        String admin = session.admin();
        String token = session.token();
        String path = session.hostPath();
        assertThat(request(HttpMethod.GET, path, admin, null, 200).at("/host/state").asText()).isEqualTo("PENDING");
        var pulse = Map.of("sessionId", session.id(), "seq", 1, "sentAt", Instant.now());
        var first = request(HttpMethod.POST, "/ingest/heartbeats", token, pulse, 200);
        assertThat(first.path("heartbeatResult").asText()).isEqualTo("ACCEPTED");
        var online = request(HttpMethod.GET, path, admin, null, 200).get("host");
        assertThat(online.path("state").asText()).isEqualTo("ONLINE");
        assertThat(online.path("lastHeartbeatAt").asText()).isEqualTo(first.get("serverTime").asText());
        var replay = request(HttpMethod.POST, "/ingest/heartbeats", token, pulse, 200);
        assertThat(replay.path("heartbeatResult").asText()).isEqualTo("DUPLICATE");
        var latest = request(HttpMethod.GET, path, admin, null, 200).get("host");
        assertThat(latest.get("lastHeartbeatAt")).isEqualTo(online.get("lastHeartbeatAt"));
    }
}
