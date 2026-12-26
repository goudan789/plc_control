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
        properties = {"workshop.initial-password=integration-password", "workshop.count-reviewer-initial-password=integration-password",
                "workshop.material-requester-initial-password=integration-password", "workshop.scan.enabled=false",
                "spring.datasource.url=jdbc:mysql://127.0.0.1:${MYSQL_PORT:3306}/plc_control_test?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"})
@org.springframework.context.annotation.Import(HostApiTest.TimeConfig.class)
class HostApiTest {
    @org.springframework.boot.test.context.TestConfiguration
    static class TimeConfig {
        static volatile Instant fixed;

        @org.springframework.context.annotation.Bean
        @org.springframework.context.annotation.Primary
        MonitorTime controlledTime(org.springframework.jdbc.core.simple.JdbcClient db) {
            return new MonitorTime(db) {
                @Override Instant now() { return fixed == null ? super.now() : fixed; }
            };
        }
    }

    @Autowired HostMonitoring monitoring;

    private ServletWebServerApplicationContext secondServer(String... options) {
        var args = new java.util.ArrayList<>(List.of("--server.port=0", "--workshop.scan.enabled=false",
                "--spring.datasource.url=" + environment.getRequiredProperty("spring.datasource.url")));
        args.addAll(List.of(options));
        return (ServletWebServerApplicationContext) new SpringApplicationBuilder(Workshop.class, TimeConfig.class)
                .run(args.toArray(String[]::new));
    }

    @Test
    void concurrentTimeoutSurvivesRestartAndRecoversOnlyOnSpacedHeartbeats() throws Exception {
        var host = connectHost();
        var viewer = login("duty");
        var base = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        var pool = Executors.newFixedThreadPool(2);
        try {
            TimeConfig.fixed = base;
            pulse(host, 1);
            TimeConfig.fixed = base.plusMillis(19999);
            monitoring.scan();
            assertThat(readHost(host, viewer).path("state").asText()).isEqualTo("ONLINE");
            TimeConfig.fixed = base.plusSeconds(20);
            String id;
            try (var other = secondServer()) {
                var gate = new CyclicBarrier(2);
                var scans = List.of(monitoring, other.getBean(HostMonitoring.class)).stream().map(scanner ->
                        pool.submit(() -> { gate.await(10, TimeUnit.SECONDS); scanner.scan(); return true; })).toList();
                for (var scan : scans) scan.get(30,TimeUnit.SECONDS);
                var offline = readHost(host, viewer);
                assertThat(offline.path("state").asText()).isEqualTo("OFFLINE");
                id = offline.at("/activeAlertIds/0").asText();
            }
            try (var restarted = secondServer()) {
                restarted.getBean(HostMonitoring.class).scan();
                var history = request(HttpMethod.GET, "/alerts?status=ACTIVE&hostId=" + host.hostPath().substring(7), viewer, null, 200);
                assertThat(history.path("total").asInt()).isEqualTo(1);
                assertThat(history.at("/items/0/alertId").asText()).isEqualTo(id);
                assertThat(Instant.parse(history.at("/items/0/triggerEvidence/lastHeartbeatAt").asText())).isEqualTo(base);
                assertThat(Instant.parse(history.at("/items/0/detectedAt").asText())).isEqualTo(TimeConfig.fixed);
            }
            pulse(host, 2);
            assertThat(readHost(host, viewer).path("state").asText()).isEqualTo("RECOVERING");
            TimeConfig.fixed = base.plusMillis(22999);
            pulse(host, 3);
            assertThat(readHost(host, viewer).path("recoveryHeartbeatCount").asInt()).isEqualTo(1);
            TimeConfig.fixed = base.plusSeconds(23);
            pulse(host, 4);
            assertThat(readHost(host, viewer).path("recoveryHeartbeatCount").asInt()).isEqualTo(2);
            TimeConfig.fixed = base.plusMillis(33001);
            monitoring.scan();
            assertThat(readHost(host, viewer).path("recoveryHeartbeatCount").asInt()).isZero();
            pulse(host, 5);
            TimeConfig.fixed = TimeConfig.fixed.plusSeconds(10);
            pulse(host, 6);
            TimeConfig.fixed = TimeConfig.fixed.plusSeconds(3);
            pulse(host, 7);
            assertThat(readHost(host, viewer).path("state").asText()).isEqualTo("ONLINE");
            var alert = request(HttpMethod.GET, "/alerts/" + id, viewer, null, 200);
            assertThat(alert.path("status").asText()).isEqualTo("RECOVERED");
            assertThat(alert.at("/recoveryEvidence/heartbeatTimes").size()).isEqualTo(3);
            assertThat(Instant.parse(alert.path("recoveredAt").asText())).isEqualTo(TimeConfig.fixed);
            TimeConfig.fixed = TimeConfig.fixed.plusSeconds(20);
            monitoring.scan();
            assertThat(readHost(host, viewer).at("/activeAlertIds/0").asText()).isNotBlank().isNotEqualTo(id);
        } finally {
            pool.shutdownNow();
            TimeConfig.fixed = null;
        }
    }

    @Test
    void heartbeatWinningAtDeadlinePreventsAnAlertAndScannerSkipsBusyHost() throws Exception {
        var first = connectHost();
        var second = connectHost();
        var busy = first.hostPath().compareTo(second.hostPath()) < 0 ? first : second;
        var free = busy == first ? second : first;
        var base = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        var worker = Executors.newSingleThreadExecutor();
        try {
            TimeConfig.fixed = base;
            pulse(busy, 1);
            pulse(free, 1);
            TimeConfig.fixed = base.plusSeconds(20);
            pulse(busy, 2);
            monitoring.scan();
            assertThat(readHost(busy, busy.admin()).path("state").asText()).isEqualTo("ONLINE");
            assertThat(readHost(free, free.admin()).path("state").asText()).isEqualTo("OFFLINE");
            TimeConfig.fixed = base.plusSeconds(21);
            var late = request(HttpMethod.POST, "/ingest/heartbeats", free.token(),
                    Map.of("seq",2,"sessionId",free.id(),"sentAt",base.plusSeconds(19)), 200);
            assertThat(late.path("heartbeatResult").asText()).isEqualTo("ACCEPTED");
            assertThat(readHost(free, free.admin()).path("recoveryHeartbeatCount").asInt()).isOne();

            TimeConfig.fixed = base.plusSeconds(40);
            transactions.executeWithoutResult(tx -> {
                jdbc.sql("SELECT id FROM host WHERE id=? FOR UPDATE").param(busy.hostPath().substring(7))
                        .query(String.class).single();
                try {
                    worker.submit(monitoring::scan).get(3, TimeUnit.SECONDS);
                } catch (Exception e) { throw new AssertionError("Scanner blocked on a busy host", e); }
            });
            assertThat(readHost(busy, busy.admin()).path("state").asText()).isEqualTo("ONLINE");
            assertThat(readHost(free, free.admin()).path("recoveryHeartbeatCount").asInt()).isZero();
            monitoring.scan();
            assertThat(readHost(busy, busy.admin()).path("state").asText()).isEqualTo("OFFLINE");
        } finally {
            worker.shutdownNow();
            TimeConfig.fixed = null;
        }
    }

    @Autowired org.springframework.transaction.support.TransactionTemplate transactions;
    @Autowired org.springframework.jdbc.core.simple.JdbcClient jdbc;

    @Test
    void collectorRegistrationRequiresAdminAndCodesAreUniqueWithinOneHost() {
        var host = connectHost();
        var url = host.hostPath() + "/collectors";
        var data = Map.of("code"," sensor_1 ","name"," 温度 ");
        request(HttpMethod.POST,url,login("duty"),data,403);
        var created = request(HttpMethod.POST,url,host.admin(),data,201);
        assertThat(created.path("code").asText()).isEqualTo("SENSOR_1");
        request(HttpMethod.POST,url,host.admin(),Map.of("code","SENSOR_1","name","温度"),409);
        var other = connectHost();
        request(HttpMethod.POST,other.hostPath()+"/collectors",other.admin(),data,201);
        var detail = request(HttpMethod.GET,host.hostPath(),login("duty"),null,200);
        assertThat(detail.at("/collectors/0/state").asText()).isEqualTo("PENDING");
        assertThat(detail.at("/collectors/0/collectorId")).isEqualTo(created.get("collectorId"));
        assertThat(detail.at("/host/collectorCount").asInt()).isOne();
        assertThat(detail.toString()).doesNotContain("ingestToken");
    }

    @Test
    void freshCollectorStaysOnlineWhileHostIsOfflineAndAllSilentSignalsYieldOnlyHostAlert() {
        var host = connectHost();
        var a = collector(host,"A");
        var b = collector(host,"B");
        var base = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        try {
            TimeConfig.fixed = base;
            pulse(host,1); pulse(a,1); pulse(b,1);
            TimeConfig.fixed = base.plusSeconds(19);
            pulse(a,2); pulse(b,2);
            TimeConfig.fixed = base.plusSeconds(20);
            monitoring.scan();
            var detail = request(HttpMethod.GET,host.hostPath(),host.admin(),null,200);
            assertThat(detail.at("/host/state").asText()).isEqualTo("OFFLINE");
            assertThat(detail.at("/collectors/0/state").asText()).isEqualTo("ONLINE");
            assertThat(detail.at("/collectors/1/state").asText()).isEqualTo("ONLINE");
            TimeConfig.fixed = base.plusSeconds(39);
            monitoring.scan();
            detail = request(HttpMethod.GET,host.hostPath(),host.admin(),null,200);
            assertThat(detail.at("/collectors/0/state").asText()).isEqualTo("UNCONFIRMED");
            assertThat(detail.at("/collectors/1/state").asText()).isEqualTo("UNCONFIRMED");
            var alerts = request(HttpMethod.GET,"/alerts?hostId="+host.hostPath().substring(7),host.admin(),null,200);
            assertThat(alerts.path("total").asInt()).isOne();
            assertThat(alerts.at("/items/0/type").asText()).isEqualTo("HOST_HEARTBEAT_LOST");
        } finally { TimeConfig.fixed = null; }
    }

    @Test
    void onlineCollectorKeepsItsDeadlineWhenHostRecoveryWinsAtTheSameInstant() {
        var host = connectHost();
        var child = collector(host,"A");
        var base = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        try {
            TimeConfig.fixed = base;
            pulse(host,1);
            TimeConfig.fixed = base.plusSeconds(10);
            pulse(child,1);
            TimeConfig.fixed = base.plusSeconds(20);
            monitoring.scan();
            pulse(host,2);
            TimeConfig.fixed = base.plusSeconds(25);
            pulse(host,3);
            TimeConfig.fixed = base.plusMillis(29999);
            monitoring.scan();
            assertThat(request(HttpMethod.GET,host.hostPath(),host.admin(),null,200)
                    .at("/collectors/0/state").asText()).isEqualTo("ONLINE");
            TimeConfig.fixed = base.plusSeconds(30);
            pulse(host,4);
            monitoring.scan();
            var detail = request(HttpMethod.GET,host.hostPath(),host.admin(),null,200);
            assertThat(detail.at("/host/state").asText()).isEqualTo("ONLINE");
            assertThat(detail.at("/collectors/0/state").asText()).isEqualTo("OFFLINE");
        } finally { TimeConfig.fixed = null; }
    }

    @Test
    void resumedCollectorRejectsDelayedEvidenceEvenAfterFirstNewHeartbeat() {
        var host = connectHost();
        var child = collector(host,"A");
        var base = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        try {
            TimeConfig.fixed = base;
            pulse(host,1); pulse(child,1);
            TimeConfig.fixed = base.plusSeconds(20);
            monitoring.scan();
            pulse(host,2);
            TimeConfig.fixed = base.plusSeconds(25);
            pulse(host,3);
            TimeConfig.fixed = base.plusSeconds(30);
            pulse(host,4);
            TimeConfig.fixed = base.plusSeconds(31);
            pulse(child,2);
            TimeConfig.fixed = base.plusSeconds(34);
            var late = request(HttpMethod.POST,"/ingest/heartbeats",child.token(),
                    Map.of("seq",3,"sessionId",child.id(),"sentAt",base.plusSeconds(29)),200);
            assertThat(late.path("heartbeatResult").asText()).isEqualTo("OBSERVED_ONLY");
            var detail = request(HttpMethod.GET,host.hostPath(),host.admin(),null,200);
            assertThat(Instant.parse(detail.at("/collectors/0/lastHeartbeatAt").asText())).isEqualTo(base.plusSeconds(31));
        } finally { TimeConfig.fixed = null; }
    }

    @Test
    void liveProgressStallsAtThirtySecondsDespiteValidHeartbeatsAndRecoversWithNewSample() {
        var host = connectHost();
        var child = collector(host, "A");
        var base = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        String alerts = "/alerts?type=DATA_STALE&hostId=" + host.hostPath().substring(7);
        try {
            TimeConfig.fixed = base;
            pulse(host, 1);
            assertThat(sample(child, 1, 1, base, "LIVE").path("progressResult").asText()).isEqualTo("ADVANCED");
            TimeConfig.fixed = base.plusSeconds(5);
            assertThat(sample(child, 2, 2, TimeConfig.fixed, "LIVE").path("progressResult").asText()).isEqualTo("ADVANCED");
            TimeConfig.fixed = base.plusSeconds(18);
            pulse(host, 2);
            assertThat(sample(child, 3, 2, base.plusSeconds(5), "LIVE").path("progressResult").asText()).isEqualTo("STALE");
            TimeConfig.fixed = base.plusSeconds(25);
            pulse(host, 3);
            assertThat(sample(child, 4, 100, base, "BACKFILL").path("progressResult").asText()).isEqualTo("BACKFILL");
            assertThat(sample(child, 5, 1, TimeConfig.fixed, "LIVE").path("progressResult").asText()).isEqualTo("STALE");
            TimeConfig.fixed = base.plusMillis(34999);
            monitoring.scan();
            assertThat(request(HttpMethod.GET, alerts, host.admin(), null, 200).path("total").asInt()).isZero();
            TimeConfig.fixed = base.plusSeconds(35);
            monitoring.scan();
            monitoring.scan();
            var history = request(HttpMethod.GET, alerts, host.admin(), null, 200);
            assertThat(history.path("total").asInt()).isOne();
            String id = history.at("/items/0/alertId").asText();
            var detail = request(HttpMethod.GET, host.hostPath(), host.admin(), null, 200);
            assertThat(detail.at("/collectors/0/state").asText()).isEqualTo("ONLINE");
            assertThat(detail.at("/collectors/0/dataState").asText()).isEqualTo("STALE");
            assertThat(Instant.parse(detail.at("/collectors/0/lastLiveReceivedAt").asText())).isEqualTo(base.plusSeconds(5));
            TimeConfig.fixed = base.plusSeconds(36);
            var accepted = sample(child, 6, 3, TimeConfig.fixed, "LIVE");
            assertThat(accepted.path("progressResult").asText()).isEqualTo("ADVANCED");
            var recovered = request(HttpMethod.GET, "/alerts/" + id, host.admin(), null, 200);
            assertThat(recovered.path("status").asText()).isEqualTo("RECOVERED");
            assertThat(recovered.at("/recoveryEvidence/sampleSeq").asLong()).isEqualTo(3L);
        } finally { TimeConfig.fixed = null; }
    }

    @Test
    void collectorWithoutSamplesTimesOutFromFirstOnlineAndDefersWhileOffline() {
        var host = connectHost();
        var a = collector(host, "A");
        var b = collector(host, "B");
        var base = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        String alerts = "/alerts?type=DATA_STALE&hostId=" + host.hostPath().substring(7);
        try {
            TimeConfig.fixed = base;
            pulse(host, 1); pulse(a, 1); pulse(b, 1);
            TimeConfig.fixed = base.plusSeconds(19);
            pulse(host, 2); pulse(a, 2);
            TimeConfig.fixed = base.plusMillis(29999);
            monitoring.scan();
            assertThat(request(HttpMethod.GET, alerts, host.admin(), null, 200).path("total").asInt()).isZero();
            TimeConfig.fixed = base.plusSeconds(30);
            monitoring.scan();
            var detail = request(HttpMethod.GET, host.hostPath(), host.admin(), null, 200);
            assertThat(detail.at("/collectors/0/dataState").asText()).isEqualTo("STALE");
            assertThat(detail.at("/collectors/1/dataState").asText()).isEqualTo("UNOBSERVABLE");
            var history = request(HttpMethod.GET, alerts, host.admin(), null, 200);
            assertThat(history.path("total").asInt()).isOne();
            assertThat(history.at("/items/0/subjectId")).isEqualTo(detail.at("/collectors/0/collectorId"));
            assertThat(history.at("/items/0/triggerEvidence/lastLiveSampledAt").isNull()).isTrue();
            assertThat(Instant.parse(history.at("/items/0/triggerEvidence/baselineAt").asText())).isEqualTo(base);
        } finally { TimeConfig.fixed = null; }
    }

    @Test
    void stalledDataRecoversFromRecentSampleOnceCollectorIsOnlineAgain() {
        var host = connectHost();
        var child = collector(host, "A");
        var base = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        String alerts = "/alerts?type=DATA_STALE&hostId=" + host.hostPath().substring(7);
        try {
            TimeConfig.fixed = base;
            pulse(host, 1);
            sample(child, 1, 1, base, "LIVE");
            TimeConfig.fixed = base.plusSeconds(16);
            pulse(host, 2); pulse(child, 2);
            TimeConfig.fixed = base.plusSeconds(30);
            monitoring.scan();
            TimeConfig.fixed = base.plusSeconds(35);
            pulse(host, 3);
            TimeConfig.fixed = base.plusSeconds(36);
            monitoring.scan();
            sample(child, 3, 2, TimeConfig.fixed, "LIVE");
            assertThat(request(HttpMethod.GET, alerts + "&status=ACTIVE", host.admin(), null, 200).path("total").asInt()).isOne();
            TimeConfig.fixed = base.plusSeconds(41);
            pulse(child, 4);
            TimeConfig.fixed = base.plusSeconds(46);
            pulse(child, 5);
            var detail = request(HttpMethod.GET, host.hostPath(), host.admin(), null, 200);
            assertThat(detail.at("/collectors/0/state").asText()).isEqualTo("ONLINE");
            assertThat(detail.at("/collectors/0/dataState").asText()).isEqualTo("FRESH");
            var recovered = request(HttpMethod.GET, alerts + "&status=RECOVERED", host.admin(), null, 200);
            assertThat(recovered.path("total").asInt()).isOne();
            assertThat(Instant.parse(recovered.at("/items/0/recoveryEvidence/receivedAt").asText())).isEqualTo(base.plusSeconds(36));
            TimeConfig.fixed = base.plusSeconds(64);
            pulse(host, 4); pulse(child, 6);
            TimeConfig.fixed = base.plusMillis(75999);
            monitoring.scan();
            assertThat(request(HttpMethod.GET, alerts + "&status=ACTIVE", host.admin(), null, 200).path("total").asInt()).isZero();
            TimeConfig.fixed = base.plusSeconds(76);
            monitoring.scan();
            assertThat(request(HttpMethod.GET, alerts + "&status=ACTIVE", host.admin(), null, 200).path("total").asInt()).isOne();
        } finally { TimeConfig.fixed = null; }
    }

    @Test
    void sampleReplayChecksFullPayloadAndNewSessionCanRestartItsSampleSequence() {
        var host = connectHost();
        var child = collector(host, "A");
        var base = Instant.now().plusSeconds(1).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        try {
            TimeConfig.fixed = base;
            pulse(host, 1);
            assertThat(sample(child, 1, 50, base, "LIVE").path("progressResult").asText()).isEqualTo("ADVANCED");
            var replay = sample(child, 1, 50, base, "LIVE");
            assertThat(replay.path("heartbeatResult").asText()).isEqualTo("DUPLICATE");
            assertThat(replay.path("progressResult").asText()).isEqualTo("NOT_EVALUATED");
            var conflict = request(HttpMethod.POST, "/ingest/heartbeats", child.token(),
                    Map.of("sessionId",child.id(),"seq",1,"sentAt",base,
                            "progress",Map.of("sampleSeq",51,"sampledAt",base,"kind","LIVE")),409);
            assertThat(conflict.path("code").asText()).isEqualTo("SEQUENCE_REUSED");
            TimeConfig.fixed = base.plusSeconds(5);
            var opened = request(HttpMethod.POST, "/ingest/sessions", child.token(),
                    Map.of("startupId", UUID.randomUUID(), "startedAt", TimeConfig.fixed), 201);
            var restarted = new ConnectedHost(child.admin(), child.hostPath(), child.token(), opened.path("sessionId").asText());
            assertThat(sample(restarted, 1, 1, base, "LIVE").path("progressResult").asText()).isEqualTo("STALE");
            assertThat(sample(restarted, 2, 1, TimeConfig.fixed, "LIVE").path("progressResult").asText()).isEqualTo("ADVANCED");
        } finally { TimeConfig.fixed = null; }
    }

    @Test
    void rotationRevokesOnlyItsOwnTokenAndKeepsAlertAndRealSampleHistory() {
        var host = connectHost();
        var child = collector(host, "A");
        var sibling = collector(host, "B");
        var viewer = login("duty");
        var base = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        try {
            TimeConfig.fixed = base;
            pulse(host, 1);
            sample(child, 1, 24, base, "LIVE");
            TimeConfig.fixed = base.plusSeconds(19);
            pulse(host, 2);
            pulse(sibling, 1);
            TimeConfig.fixed = base.plusSeconds(20);
            monitoring.scan();
            TimeConfig.fixed = base.plusSeconds(21);
            pulse(child, 2);
            var before = request(HttpMethod.GET, host.hostPath(), viewer, null, 200).at("/collectors/0");
            String alert = before.at("/activeAlertIds/0").asText();
            assertThat(before.path("recoveryHeartbeatCount").asInt()).isOne();
            var target = Map.of("subjectType", "COLLECTOR", "subjectId", before.get("collectorId").asText());
            request(HttpMethod.POST, "/ingest-credentials/rotate", viewer, target, 403);
            TimeConfig.fixed = base.plusSeconds(22);
            var token = request(HttpMethod.POST, "/ingest-credentials/rotate", host.admin(), target, 200)
                    .get("ingestToken").asText();
            assertThat(token).isNotBlank().isNotEqualTo(child.token());
            var oldPulse = Map.of("sessionId", child.id(), "seq", 3, "sentAt", TimeConfig.fixed);
            request(HttpMethod.POST, "/ingest/heartbeats", child.token(), oldPulse, 401);
            assertThat(request(HttpMethod.POST, "/ingest/heartbeats", sibling.token(), oldPulse, 403).path("code").asText())
                    .isEqualTo("FORBIDDEN");
            assertThat(request(HttpMethod.POST, "/ingest/heartbeats", token, oldPulse, 409).path("code").asText())
                    .isEqualTo("SESSION_REPLACED");
            request(HttpMethod.POST, "/ingest/heartbeats", token,
                    Map.of("sessionId", sibling.id(), "seq", 2, "sentAt", TimeConfig.fixed), 403);
            pulse(sibling, 2);
            var opened = request(HttpMethod.POST, "/ingest/sessions", token,
                    Map.of("startupId", UUID.randomUUID(), "startedAt", TimeConfig.fixed), 201);
            var after = request(HttpMethod.GET, host.hostPath(), viewer, null, 200).at("/collectors/0");
            assertThat(after.path("lastHeartbeatAt")).isEqualTo(before.path("lastHeartbeatAt"));
            assertThat(after.path("lastLiveSampledAt")).isEqualTo(before.path("lastLiveSampledAt"));
            assertThat(after.path("recoveryHeartbeatCount").asInt()).isZero();
            assertThat(after.at("/activeAlertIds/0").asText()).isEqualTo(alert);
            assertThat(request(HttpMethod.GET, "/alerts/" + alert, viewer, null, 200).path("subjectId"))
                    .isEqualTo(before.path("collectorId"));
            var restarted = new ConnectedHost(child.admin(), child.hostPath(), token, opened.path("sessionId").asText());
            TimeConfig.fixed = base.plusSeconds(23);
            assertThat(sample(restarted, 1, 1, TimeConfig.fixed, "LIVE").path("progressResult").asText()).isEqualTo("ADVANCED");
        } finally { TimeConfig.fixed = null; }
    }

    @Test
    void startupRetryReturnsSameSessionAndRetiredStartsCannotReplaceTheCurrentSession() {
        var host = connectHost();
        var base = Instant.now().plusSeconds(1).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        try {
            TimeConfig.fixed = base;
            pulse(host, 1);
            var last = readHost(host, host.admin()).path("lastHeartbeatAt");
            var first = Map.of("startupId", UUID.randomUUID(), "startedAt", base);
            var opened = request(HttpMethod.POST, "/ingest/sessions", host.token(), first, 201);
            assertThat(request(HttpMethod.POST, "/ingest/sessions", host.token(), first, 200).path("sessionId"))
                    .isEqualTo(opened.path("sessionId"));
            var changed = Map.of("startupId", first.get("startupId"), "startedAt", base.plusSeconds(1));
            assertThat(request(HttpMethod.POST, "/ingest/sessions", host.token(), changed, 409).path("code").asText())
                    .isEqualTo("STARTUP_ID_REUSED");
            var outdated = Map.of("startupId", UUID.randomUUID(), "startedAt", base);
            assertThat(request(HttpMethod.POST, "/ingest/sessions", host.token(), outdated, 409).path("code").asText())
                    .isEqualTo("STARTUP_STALE");
            TimeConfig.fixed = base.plusSeconds(1);
            var next = Map.of("startupId", UUID.randomUUID(), "startedAt", TimeConfig.fixed);
            request(HttpMethod.POST, "/ingest/sessions", host.token(), next, 201);
            assertThat(request(HttpMethod.POST, "/ingest/sessions", host.token(), first, 409).path("code").asText())
                    .isEqualTo("SESSION_REPLACED");
            assertThat(request(HttpMethod.POST, "/ingest/heartbeats", host.token(),
                    Map.of("sessionId", opened.path("sessionId").asText(), "seq", 1, "sentAt", TimeConfig.fixed), 409)
                    .path("code").asText()).isEqualTo("SESSION_REPLACED");
            var rotated = request(HttpMethod.POST, "/ingest-credentials/rotate", host.admin(),
                    Map.of("subjectType", "HOST", "subjectId", host.hostPath().substring(7)), 200).get("ingestToken").asText();
            request(HttpMethod.POST, "/ingest/sessions", host.token(), next, 401);
            assertThat(request(HttpMethod.POST, "/ingest/sessions", rotated, next, 409).path("code").asText())
                    .isEqualTo("SESSION_REPLACED");
            var freshIdAtOldTime = Map.of("startupId", UUID.randomUUID(), "startedAt", TimeConfig.fixed);
            assertThat(request(HttpMethod.POST, "/ingest/sessions", rotated, freshIdAtOldTime, 409).path("code").asText())
                    .isEqualTo("STARTUP_STALE");
            TimeConfig.fixed = base.plusSeconds(2);
            request(HttpMethod.POST, "/ingest/sessions", rotated,
                    Map.of("startupId", UUID.randomUUID(), "startedAt", TimeConfig.fixed), 201);
            assertThat(readHost(host, host.admin()).path("lastHeartbeatAt")).isEqualTo(last);
        } finally { TimeConfig.fixed = null; }
    }

    @Test
    void dutyCreatesAndFindsWorkOrdersForActiveAndRecoveredAlerts() {
        var host = connectHost();
        var duty = login("duty");
        var base = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        try {
            String active = loseHost(host, base);
            var path = "/alerts/" + active + "/work-order";
            request(HttpMethod.POST, path, login("buyer"), null, 403);
            request(HttpMethod.POST, path, login("repair1"), null, 403);
            var created = request(HttpMethod.POST, path, duty, Map.of("note", "  检查网线  "), 201);
            String id = created.path("workOrderId").asText();
            assertThat(created.path("status").asText()).isEqualTo("UNASSIGNED");
            assertThat(request(HttpMethod.POST, path, duty, Map.of("note", "重试"), 200).path("workOrderId").asText()).isEqualTo(id);
            var list = request(HttpMethod.GET, "/work-orders?alertId=" + active + "&status=UNASSIGNED", host.admin(), null, 200);
            assertThat(list.path("total").asInt()).isOne();
            assertThat(list.at("/items/0/alertId").asText()).isEqualTo(active);
            var detail = request(HttpMethod.GET, "/work-orders/" + id, login("repair1"), null, 200);
            assertThat(detail.at("/events/0/action").asText()).isEqualTo("CREATED");
            assertThat(detail.at("/events/0/detail").asText()).isEqualTo("检查网线");
            assertThat(detail.at("/events/0/actorId").asText()).isNotBlank();
            assertThat(detail.path("events").size()).isOne();
            assertThat(request(HttpMethod.GET, "/alerts/" + active, duty, null, 200).path("workOrderId").asText()).isEqualTo(id);

            var another = connectHost();
            var nextBase = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
            String recovered = loseHost(another, nextBase);
            pulse(another, 2);
            TimeConfig.fixed = nextBase.plusSeconds(25);
            pulse(another, 3);
            TimeConfig.fixed = nextBase.plusSeconds(30);
            pulse(another, 4);
            var historical = request(HttpMethod.POST, "/alerts/" + recovered + "/work-order", duty, null, 201);
            assertThat(historical.path("status").asText()).isEqualTo("UNASSIGNED");
            assertThat(Instant.parse(historical.path("alertRecoveredAt").asText())).isEqualTo(TimeConfig.fixed);
        } finally { TimeConfig.fixed = null; }
    }

    @Test
    void twoServersCreateOneWorkOrderAndOneEventForTheSameAlert() throws Exception {
        var host = connectHost();
        var duty1 = login("duty");
        jdbc.sql("""
                INSERT IGNORE INTO workshop_user(id,username,password_hash,user_role)
                SELECT UUID(),'duty-work-order-test',password_hash,user_role FROM workshop_user WHERE username='duty'
                """).update();
        var duty2 = login("duty-work-order-test");
        var pool = Executors.newFixedThreadPool(2);
        try {
            String alertId = loseHost(host, Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS));
            var barrier = new CyclicBarrier(2);
            try (var other = secondServer()) {
                String path = "/api/v1/alerts/" + alertId + "/work-order";
                var first = pool.submit(() -> postTogether(client.getRootUri() + path, duty1, Map.of(), barrier));
                var second = pool.submit(() -> postTogether("http://127.0.0.1:" + other.getWebServer().getPort() + path, duty2, Map.of(), barrier));
                var a = first.get(20, TimeUnit.SECONDS);
                var b = second.get(20, TimeUnit.SECONDS);
                assertThat(List.of(a.getStatusCode().value(), b.getStatusCode().value())).containsExactlyInAnyOrder(201, 200);
                String id = a.getBody().path("workOrderId").asText();
                assertThat(b.getBody().path("workOrderId").asText()).isEqualTo(id);
                var detail = request(HttpMethod.GET, "/work-orders/" + id, duty1, null, 200);
                assertThat(detail.path("events").size()).isOne();
                assertThat(detail.at("/alert/workOrderId").asText()).isEqualTo(id);
            }
        } finally {
            pool.shutdownNow();
            TimeConfig.fixed = null;
        }
    }

    private ResponseEntity<JsonNode> postTogether(String path, String token, Map<String,?> body, CyclicBarrier barrier) throws Exception {
        var headers = new HttpHeaders();
        headers.setBearerAuth(token);
        barrier.await(10, TimeUnit.SECONDS);
        return client.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), JsonNode.class);
    }

    @Test
    void rejectedEventRollsBackTheWorkOrderAndRetryCanCreateItOnce() {
        var host = connectHost();
        var duty = login("duty");
        String marker = "event-failure-" + UUID.randomUUID();
        try {
            String alertId = loseHost(host, Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS));
            String path = "/alerts/" + alertId + "/work-order";
            // Give only this test's event a real MySQL constraint failure.
            jdbc.sql("ALTER TABLE work_order_event ADD CONSTRAINT reject_test_event CHECK (detail <> '" + marker + "')").update();
            try {
                assertThat(request(HttpMethod.POST, path, duty, Map.of("note", marker), 503).path("code").asText())
                        .isEqualTo("TEMPORARILY_UNAVAILABLE");
                assertThat(request(HttpMethod.GET, "/work-orders?alertId=" + alertId, duty, null, 200).path("total").asInt()).isZero();
                assertThat(request(HttpMethod.GET, "/alerts/" + alertId, duty, null, 200).path("workOrderId").isNull()).isTrue();
            } finally {
                jdbc.sql("ALTER TABLE work_order_event DROP CHECK reject_test_event").update();
            }
            String id = request(HttpMethod.POST, path, duty, Map.of("note", marker), 201).path("workOrderId").asText();
            assertThat(request(HttpMethod.POST, path, duty, Map.of("note", marker), 200).path("workOrderId").asText()).isEqualTo(id);
            var detail = request(HttpMethod.GET, "/work-orders/" + id, duty, null, 200);
            assertThat(detail.path("events").size()).isOne();
            assertThat(detail.at("/events/0/detail").asText()).isEqualTo(marker);
        } finally { TimeConfig.fixed = null; }
    }

    @Test
    void lockedHostReturnsRetryableWorkOrderFailure() {
        var host = connectHost();
        var duty = login("duty");
        try {
            String alert = loseHost(host, Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS));
            try (var other = secondServer("--spring.datasource.hikari.connection-init-sql=SET SESSION innodb_lock_wait_timeout=1")) {
                var headers = new HttpHeaders();
                headers.setBearerAuth(duty);
                String url = "http://127.0.0.1:" + other.getWebServer().getPort() + "/api/v1/alerts/" + alert + "/work-order";
                transactions.executeWithoutResult(tx -> {
                    jdbc.sql("SELECT id FROM host WHERE id=? FOR UPDATE").param(host.hostPath().substring(7))
                            .query(String.class).single();
                    var reply = client.exchange(url, HttpMethod.POST, new HttpEntity<>(Map.of(), headers), JsonNode.class);
                    assertThat(reply.getStatusCode().value()).isEqualTo(503);
                    assertThat(reply.getBody().path("code").asText()).isEqualTo("TEMPORARILY_UNAVAILABLE");
                });
            }
            assertThat(request(HttpMethod.GET, "/work-orders?alertId=" + alert, duty, null, 200).path("total").asInt()).isZero();
            request(HttpMethod.POST, "/alerts/" + alert + "/work-order", duty, null, 201);
        } finally { TimeConfig.fixed = null; }
    }

    @Test
    void hostPauseCoversCollectorsAndTheirOwnPauseSurvivesParentEnd() {
        var host = connectHost();
        var child = collector(host, "A");
        collector(host, "B");
        var duty = login("duty");
        var base = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        try {
            TimeConfig.fixed = base;
            pulse(host, 1);
            pulse(child, 1);
            var initial = request(HttpMethod.GET, host.hostPath(), duty, null, 200);
            String childId = initial.at("/collectors/0/collectorId").asText();
            String hostId = initial.at("/host/hostId").asText();
            var body = pauseBody("HOST", hostId, base.plusSeconds(40));
            request(HttpMethod.POST, "/monitoring-pauses", login("repair1"), body, 403);
            var tooFar = request(HttpMethod.POST, "/monitoring-pauses", duty,
                    pauseBody("HOST", hostId, Instant.parse("+10000-01-01T00:00:00Z")), 400);
            assertThat(tooFar.at("/fields/endsAt").isTextual()).isTrue();
            var parent = request(HttpMethod.POST, "/monitoring-pauses", duty, body, 201);
            assertThat(request(HttpMethod.POST, "/monitoring-pauses", duty, body, 200).path("pauseId")).isEqualTo(parent.path("pauseId"));
            var changed = new java.util.HashMap<>(body);
            changed.put("reason", "改了原因");
            assertThat(request(HttpMethod.POST, "/monitoring-pauses", duty, changed, 409).path("code").asText())
                    .isEqualTo("IDEMPOTENCY_KEY_REUSED");
            changed.put("subjectId", UUID.randomUUID().toString());
            assertThat(request(HttpMethod.POST, "/monitoring-pauses", duty, changed, 409).path("code").asText())
                    .isEqualTo("IDEMPOTENCY_KEY_REUSED");
            var conflict = request(HttpMethod.POST, "/monitoring-pauses", duty, pauseBody("HOST",hostId,base.plusSeconds(45)), 409);
            assertThat(conflict.path("code").asText()).isEqualTo("PAUSE_EXISTS");
            assertThat(conflict.path("pauseId")).isEqualTo(parent.path("pauseId"));
            var direct = request(HttpMethod.POST, "/monitoring-pauses", duty, pauseBody("COLLECTOR",childId,base.plusSeconds(60)), 201);
            var paused = request(HttpMethod.GET, host.hostPath(), duty, null, 200);
            assertThat(paused.at("/host/state").asText()).isEqualTo("PAUSED");
            assertThat(paused.at("/collectors/0/state").asText()).isEqualTo("PAUSED");
            assertThat(paused.at("/collectors/0/effectivePauses").size()).isEqualTo(2);
            assertThat(paused.at("/collectors/1/state").asText()).isEqualTo("PAUSED");

            TimeConfig.fixed = base.plusSeconds(30);
            var ended = request(HttpMethod.POST, "/monitoring-pauses/" + parent.path("pauseId").asText() + "/end", duty, null, 200);
            assertThat(Instant.parse(ended.path("actualEndedAt").asText())).isEqualTo(TimeConfig.fixed);
            assertThat(request(HttpMethod.POST, "/monitoring-pauses", duty, body, 200).path("status").asText()).isEqualTo("ENDED");
            var still = request(HttpMethod.GET, host.hostPath(), duty, null, 200);
            assertThat(still.at("/host/state").asText()).isEqualTo("RESUMING");
            assertThat(still.at("/collectors/0/state").asText()).isEqualTo("PAUSED");
            assertThat(still.at("/collectors/1/state").asText()).isEqualTo("PENDING");
            pulse(host, 2);
            TimeConfig.fixed = base.plusSeconds(55);
            pulse(host, 3);
            TimeConfig.fixed = base.plusSeconds(60);
            monitoring.scan();
            var expired = request(HttpMethod.POST, "/monitoring-pauses/" + direct.path("pauseId").asText() + "/end", duty, null, 200);
            assertThat(Instant.parse(expired.path("actualEndedAt").asText())).isEqualTo(TimeConfig.fixed);
            assertThat(request(HttpMethod.GET, host.hostPath(), duty, null, 200).at("/collectors/0/state").asText()).isEqualTo("RESUMING");
        } finally { TimeConfig.fixed = null; }
    }

    @Test
    void pausedAndLateReportsKeepOriginalAlertAndWorkOrderAndRequireNewEvidence() {
        var host = connectHost();
        var child = collector(host, "A");
        var duty = login("duty");
        var base = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        try {
            TimeConfig.fixed = base;
            pulse(host, 1);
            sample(child, 1, 1, base, "LIVE");
            TimeConfig.fixed = base.plusSeconds(19);
            pulse(child, 2);
            TimeConfig.fixed = base.plusSeconds(20);
            monitoring.scan();
            String alert = readHost(host, duty).at("/activeAlertIds/0").asText();
            String workOrder = request(HttpMethod.POST, "/alerts/" + alert + "/work-order", duty, null, 201)
                    .path("workOrderId").asText();
            String hostId = readHost(host, duty).path("hostId").asText();
            String historyPath = "/alerts?hostId=" + hostId;
            var pause = request(HttpMethod.POST, "/monitoring-pauses", duty, pauseBody("HOST",hostId,base.plusSeconds(60)), 201);
            TimeConfig.fixed = base.plusSeconds(40);
            var pausedSample = sample(child, 3, 2, TimeConfig.fixed, "LIVE");
            assertThat(pausedSample.path("heartbeatResult").asText()).isEqualTo("OBSERVED_ONLY");
            assertThat(pausedSample.path("progressResult").asText()).isEqualTo("PAUSED");
            assertThat(reportAt(host, 2, TimeConfig.fixed).path("heartbeatResult").asText()).isEqualTo("OBSERVED_ONLY");
            monitoring.scan();
            var active = request(HttpMethod.GET, "/alerts/" + alert, duty, null, 200);
            assertThat(active.path("status").asText()).isEqualTo("ACTIVE");
            assertThat(active.path("workOrderId").asText()).isEqualTo(workOrder);
            assertThat(active.at("/pauses/0/pauseId")).isEqualTo(pause.path("pauseId"));
            assertThat(request(HttpMethod.GET, historyPath, duty, null, 200).path("total").asInt()).isOne();
            assertThat(request(HttpMethod.GET, "/work-orders/" + workOrder, duty, null, 200).path("alertId").asText()).isEqualTo(alert);

            TimeConfig.fixed = base.plusSeconds(61);
            assertThat(reportAt(host, 3, base.plusSeconds(59)).path("heartbeatResult").asText()).isEqualTo("OBSERVED_ONLY");
            assertThat(reportAt(child, 4, base.plusSeconds(59)).path("heartbeatResult").asText()).isEqualTo("OBSERVED_ONLY");
            var waiting = request(HttpMethod.GET, host.hostPath(), duty, null, 200);
            assertThat(waiting.at("/host/state").asText()).isEqualTo("RESUMING");
            assertThat(waiting.at("/collectors/0/state").asText()).isEqualTo("RESUMING");
            assertThat(Instant.parse(waiting.at("/host/lastHeartbeatAt").asText())).isEqualTo(base);
            assertThat(Instant.parse(waiting.at("/collectors/0/lastLiveSampledAt").asText())).isEqualTo(base);
            pulse(host, 4);
            TimeConfig.fixed = base.plusSeconds(66);
            pulse(host, 5);
            TimeConfig.fixed = base.plusSeconds(71);
            pulse(host, 6);
            var recovered = request(HttpMethod.GET, "/alerts/" + alert, duty, null, 200);
            assertThat(recovered.path("status").asText()).isEqualTo("RECOVERED");
            assertThat(recovered.path("workOrderId").asText()).isEqualTo(workOrder);
            assertThat(Instant.parse(recovered.at("/pauses/0/actualEndedAt").asText())).isEqualTo(base.plusSeconds(60));
            TimeConfig.fixed = base.plusMillis(79999);
            monitoring.scan();
            assertThat(request(HttpMethod.GET, historyPath, duty, null, 200).path("total").asInt()).isOne();
            TimeConfig.fixed = base.plusSeconds(80);
            monitoring.scan();
            assertThat(request(HttpMethod.GET, host.hostPath(), duty, null, 200).at("/collectors/0/state").asText()).isEqualTo("OFFLINE");
            assertThat(request(HttpMethod.GET, historyPath, duty, null, 200).path("total").asInt()).isEqualTo(2);
        } finally { TimeConfig.fixed = null; }
    }

    @Test
    void futureDatedSampleReceivedBeforePauseDoesNotRecoverDataAfterResume() {
        var host = connectHost();
        var child = collector(host, "A");
        var duty = login("duty");
        var base = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        try {
            TimeConfig.fixed = base;
            pulse(host, 1);
            sample(child, 1, 1, base, "LIVE");
            TimeConfig.fixed = base.plusSeconds(16);
            pulse(host, 2);
            pulse(child, 2);
            TimeConfig.fixed = base.plusSeconds(30);
            monitoring.scan();
            String history = "/alerts?type=DATA_STALE&status=ACTIVE&hostId=" + host.hostPath().substring(7);
            assertThat(request(HttpMethod.GET, history, duty, null, 200).path("total").asInt()).isOne();

            TimeConfig.fixed = base.plusSeconds(35);
            pulse(host, 3);
            TimeConfig.fixed = base.plusSeconds(36);
            monitoring.scan();
            Instant futureStamp = base.plusSeconds(41);
            var advanced = request(HttpMethod.POST, "/ingest/heartbeats", child.token(),
                    Map.of("sessionId", child.id(), "seq", 3, "sentAt", futureStamp,
                            "progress", Map.of("sampleSeq", 2, "sampledAt", futureStamp, "kind", "LIVE")), 200);
            assertThat(advanced.path("progressResult").asText()).isEqualTo("ADVANCED");

            TimeConfig.fixed = base.plusSeconds(37);
            String id = request(HttpMethod.GET, host.hostPath(), duty, null, 200).at("/collectors/0/collectorId").asText();
            request(HttpMethod.POST, "/monitoring-pauses", duty, pauseBody("COLLECTOR", id, base.plusSeconds(38)), 201);
            TimeConfig.fixed = base.plusSeconds(38);
            pulse(child, 4);
            TimeConfig.fixed = base.plusSeconds(43);
            pulse(child, 5);
            TimeConfig.fixed = base.plusSeconds(48);
            pulse(child, 6);
            var detail = request(HttpMethod.GET, host.hostPath(), duty, null, 200);
            assertThat(detail.at("/collectors/0/state").asText()).isEqualTo("ONLINE");
            assertThat(detail.at("/collectors/0/dataState").asText()).isEqualTo("STALE");
            assertThat(request(HttpMethod.GET, history, duty, null, 200).path("total").asInt()).isOne();
            TimeConfig.fixed = base.plusSeconds(49);
            sample(child, 7, 3, TimeConfig.fixed, "LIVE");
            assertThat(request(HttpMethod.GET, history, duty, null, 200).path("total").asInt()).isZero();
        } finally { TimeConfig.fixed = null; }
    }

    private JsonNode reportAt(ConnectedHost source, long seq, Instant sentAt) {
        return request(HttpMethod.POST, "/ingest/heartbeats", source.token(),
                Map.of("sessionId", source.id(), "seq", seq, "sentAt", sentAt), 200);
    }

    private Map<String,Object> pauseBody(String kind, String id, Instant endsAt) {
        return Map.of("subjectType", kind, "subjectId", id, "reason", "设备检修",
                "endsAt", endsAt, "requestId", UUID.randomUUID());
    }

    @Test
    void twoRepairersCanClaimTheSameVersionOnlyOnceAndOnlyTheWinnerCanCloseAfterRecovery() throws Exception {
        var host = connectHost();
        var duty = login("duty");
        var repair1 = login("repair1");
        var repair2 = login("repair2");
        var base = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        var pool = Executors.newFixedThreadPool(2);
        try {
            String alert = loseHost(host, base);
            var created = request(HttpMethod.POST, "/alerts/" + alert + "/work-order", duty, null, 201);
            String path = "/work-orders/" + created.path("workOrderId").asText();
            long version = created.path("version").asLong();
            var claim = Map.of("version", version);
            request(HttpMethod.POST, path + "/claim", duty, claim, 403);
            String winner;
            String loser;
            try (var other = secondServer()) {
                var barrier = new CyclicBarrier(2);
                String endpoint = "/api/v1" + path + "/claim";
                var first = pool.submit(() -> postTogether(client.getRootUri() + endpoint, repair1, claim, barrier));
                var second = pool.submit(() -> postTogether("http://127.0.0.1:" + other.getWebServer().getPort()
                        + endpoint, repair2, claim, barrier));
                var a = first.get(20, TimeUnit.SECONDS);
                var b = second.get(20, TimeUnit.SECONDS);
                assertThat(List.of(a.getStatusCode().value(), b.getStatusCode().value())).containsExactlyInAnyOrder(200, 409);
                boolean firstWon = a.getStatusCode().value() == 200;
                winner = firstWon ? repair1 : repair2;
                loser = firstWon ? repair2 : repair1;
                var accepted = (firstWon ? a : b).getBody();
                var conflict = (firstWon ? b : a).getBody();
                assertThat(conflict.path("code").asText()).isEqualTo("WORK_ORDER_STATE_CONFLICT");
                assertThat(conflict.path("status").asText()).isEqualTo("IN_PROGRESS");
                assertThat(conflict.path("version").asLong()).isEqualTo(version + 1);
                assertThat(conflict.path("assigneeId")).isEqualTo(accepted.path("assigneeId"));
            }
            String resolution = "已更换故障网线" + "🔧".repeat(993);
            var close = Map.of("version", version + 1, "resolution", "  " + resolution + "  ");
            request(HttpMethod.POST, path + "/close", loser, close, 403);
            var active = request(HttpMethod.POST, path + "/close", winner, close, 409);
            assertThat(active.path("code").asText()).isEqualTo("ALERT_NOT_RECOVERED");
            assertThat(active.path("version").asLong()).isEqualTo(version + 1);
            var unchanged = request(HttpMethod.GET, path, duty, null, 200);
            assertThat(unchanged.path("events").size()).isEqualTo(2);
            assertThat(unchanged.at("/events/1/action").asText()).isEqualTo("CLAIMED");

            pulse(host, 2);
            TimeConfig.fixed = base.plusSeconds(25);
            pulse(host, 3);
            TimeConfig.fixed = base.plusSeconds(30);
            pulse(host, 4);
            var recovered = request(HttpMethod.GET, path, duty, null, 200);
            assertThat(recovered.path("status").asText()).isEqualTo("IN_PROGRESS");
            assertThat(recovered.at("/alert/recoveryEvidence/heartbeatTimes").size()).isEqualTo(3);
            request(HttpMethod.POST, path + "/close", winner, Map.of("version", version + 1, "resolution", "  "), 400);
            request(HttpMethod.POST, path + "/close", winner, Map.of("version", version + 1, "resolution", true), 400);
            request(HttpMethod.POST, path + "/close", winner, Map.of("version", version + 1, "resolution", 123), 400);
            request(HttpMethod.POST, path + "/close", winner, Map.of("version", version + 1, "resolution", "测".repeat(1001)), 400);
            var stale = request(HttpMethod.POST, path + "/close", winner, Map.of("version", version, "resolution", "测试"), 409);
            assertThat(stale.path("code").asText()).isEqualTo("WORK_ORDER_STATE_CONFLICT");
            var closed = request(HttpMethod.POST, path + "/close", winner, close, 200);
            assertThat(closed.path("status").asText()).isEqualTo("CLOSED");
            assertThat(closed.path("version").asLong()).isEqualTo(version + 2);
            request(HttpMethod.POST, path + "/close", winner, close, 409);
            var history = request(HttpMethod.GET, path, loser, null, 200).path("events");
            assertThat(history.size()).isEqualTo(3);
            assertThat(history.at("/2/action").asText()).isEqualTo("CLOSED");
            assertThat(history.at("/2/detail").asText()).isEqualTo(resolution);
            assertThat(history.at("/2/actorId")).isEqualTo(closed.path("assigneeId"));
        } finally {
            pool.shutdownNow();
            TimeConfig.fixed = null;
        }
    }

    @Test
    void failedClaimEventRollsBackAssigneeStatusAndVersion() {
        var host = connectHost();
        var duty = login("duty");
        var repair = login("repair1");
        try {
            String alert = loseHost(host, Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS));
            var created = request(HttpMethod.POST, "/alerts/" + alert + "/work-order", duty, null, 201);
            String id = created.path("workOrderId").asText();
            String path = "/work-orders/" + id;
            long version = created.path("version").asLong();
            jdbc.sql("ALTER TABLE work_order_event ADD CONSTRAINT reject_claim_event CHECK (work_order_id <> '"
                    + id + "' OR action <> 'CLAIMED')").update();
            try {
                request(HttpMethod.POST, path + "/claim", repair, Map.of("version", version), 503);
                var after = request(HttpMethod.GET, path, duty, null, 200);
                assertThat(after.path("status").asText()).isEqualTo("UNASSIGNED");
                assertThat(after.path("assigneeId").isNull()).isTrue();
                assertThat(after.path("version").asLong()).isEqualTo(version);
                assertThat(after.path("events").size()).isOne();
            } finally {
                jdbc.sql("ALTER TABLE work_order_event DROP CHECK reject_claim_event").update();
            }
            request(HttpMethod.POST, path + "/claim", repair, Map.of("version", version), 200);
        } finally { TimeConfig.fixed = null; }
    }

    @Test
    void dutyReleasesWorkOrderAndAnotherRepairerClosesItWithHistoryIntact() {
        var host = connectHost();
        var duty = login("duty");
        var repair1 = login("repair1");
        var repair2 = login("repair2");
        var base = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        try {
            String alert = loseHost(host, base);
            String path = "/work-orders/" + request(HttpMethod.POST, "/alerts/" + alert + "/work-order",
                    duty, null, 201).path("workOrderId").asText();
            var assigned = request(HttpMethod.POST, path + "/claim", repair1, Map.of("version", 1), 200);
            Map<String, Object> release = Map.of("version", 2, "reason", " \u00a0维修员交班\u202f ");
            request(HttpMethod.POST, path + "/release", repair1, release, 403);
            request(HttpMethod.POST, path + "/release", login("receiver"), release, 403);
            request(HttpMethod.POST, path + "/release", duty, Map.of("version", 2, "reason", "  "), 400);
            request(HttpMethod.POST, path + "/release", duty, Map.of("version", 2, "reason", "\u00a0\u202f"), 400);
            request(HttpMethod.POST, path + "/release", duty, Map.of("version", 2, "reason", false), 400);
            request(HttpMethod.POST, path + "/release", duty, Map.of("version", 2, "reason", "交".repeat(201)), 400);
            var released = request(HttpMethod.POST, path + "/release", duty, release, 200);
            assertThat(released.path("status").asText()).isEqualTo("UNASSIGNED");
            assertThat(released.path("version").longValue()).isEqualTo(3);
            assertThat(released.path("assigneeId").isNull()).isTrue();
            var former = request(HttpMethod.POST, path + "/close", repair1, Map.of("version", 2, "resolution", "旧页面"), 409);
            assertThat(former.path("code").asText()).isEqualTo("WORK_ORDER_STATE_CONFLICT");
            request(HttpMethod.POST, path + "/close", repair2, Map.of("version", 2, "resolution", "未曾认领"), 403);
            request(HttpMethod.POST, path + "/release", duty, Map.of("version", 3, "reason", "重复退回"), 409);

            TimeConfig.fixed = base.plusSeconds(21);
            var reassigned = request(HttpMethod.POST, path + "/claim", repair2, Map.of("version", 3), 200);
            assertThat(reassigned.path("assigneeId")).isNotEqualTo(assigned.path("assigneeId"));
            request(HttpMethod.POST, path + "/close", repair1, Map.of("version", 2, "resolution", "旧页面"), 409);
            request(HttpMethod.POST, path + "/close", repair1, Map.of("version", 4, "resolution", "非当前认领人"), 403);

            TimeConfig.fixed = base.plusSeconds(22);
            pulse(host, 2);
            TimeConfig.fixed = base.plusSeconds(27);
            pulse(host, 3);
            TimeConfig.fixed = base.plusSeconds(32);
            pulse(host, 4);
            var closed = request(HttpMethod.POST, path + "/close", repair2, Map.of("version", 4, "resolution", "恢复通信"), 200);
            assertThat(closed.path("status").asText()).isEqualTo("CLOSED");
            assertThat(closed.path("version").longValue()).isEqualTo(5);
            var events = request(HttpMethod.GET, path, duty, null, 200).path("events");
            assertThat(events.size()).isEqualTo(5);
            assertThat(events.at("/1/actorName").asText()).isEqualTo("repair1");
            assertThat(events.at("/2/action").asText()).isEqualTo("RELEASED");
            assertThat(events.at("/2/actorName").asText()).isEqualTo("duty");
            assertThat(events.at("/2/detail").asText()).isEqualTo("维修员交班");
            assertThat(events.at("/3/action").asText()).isEqualTo("CLAIMED");
            assertThat(events.at("/3/actorName").asText()).isEqualTo("repair2");
            assertThat(events.at("/4/action").asText()).isEqualTo("CLOSED");
        } finally { TimeConfig.fixed = null; }
    }

    @Test
    void concurrentReleaseAndCloseCommitExactlyOneTransitionAndOneEvent() throws Exception {
        var host = connectHost();
        var duty = login("duty");
        var repair = login("repair1");
        var base = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        var pool = Executors.newFixedThreadPool(2);
        try {
            String alert = loseHost(host, base);
            String path = "/work-orders/" + request(HttpMethod.POST, "/alerts/" + alert + "/work-order",
                    duty, null, 201).path("workOrderId").asText();
            request(HttpMethod.POST, path + "/claim", repair, Map.of("version", 1), 200);
            pulse(host, 2);
            TimeConfig.fixed = base.plusSeconds(25);
            pulse(host, 3);
            TimeConfig.fixed = base.plusSeconds(30);
            pulse(host, 4);
            try (var other = secondServer()) {
                var gate = new CyclicBarrier(2);
                var release = pool.submit(() -> postTogether(client.getRootUri() + "/api/v1" + path + "/release",
                        duty, Map.of("version", 2, "reason", "临时交班"), gate));
                var close = pool.submit(() -> postTogether("http://127.0.0.1:" + other.getWebServer().getPort()
                        + "/api/v1" + path + "/close", repair, Map.of("version", 2, "resolution", "恢复通信"), gate));
                var released = release.get(20, TimeUnit.SECONDS);
                var closed = close.get(20, TimeUnit.SECONDS);
                assertThat(List.of(released.getStatusCode().value(), closed.getStatusCode().value())).containsExactlyInAnyOrder(200, 409);
                boolean releaseWon = released.getStatusCode().value() == 200;
                var conflict = (releaseWon ? closed : released).getBody();
                assertThat(conflict.path("code").asText()).isEqualTo("WORK_ORDER_STATE_CONFLICT");
                assertThat(conflict.path("version").longValue()).isEqualTo(3);
                var saved = request(HttpMethod.GET, path, duty, null, 200);
                assertThat(saved.path("status").asText()).isEqualTo(releaseWon ? "UNASSIGNED" : "CLOSED");
                assertThat(saved.path("version").longValue()).isEqualTo(3);
                assertThat(saved.path("events").size()).isEqualTo(3);
                assertThat(saved.at("/events/2/action").asText()).isEqualTo(releaseWon ? "RELEASED" : "CLOSED");
            }
        } finally {
            pool.shutdownNow();
            TimeConfig.fixed = null;
        }
    }

    private String loseHost(ConnectedHost host, Instant base) {
        TimeConfig.fixed = base;
        pulse(host, 1);
        TimeConfig.fixed = base.plusSeconds(20);
        monitoring.scan();
        String id = readHost(host, host.admin()).at("/activeAlertIds/0").asText();
        assertThat(id).isNotBlank();
        return id;
    }

    private JsonNode sample(ConnectedHost source, long seq, long sampleSeq, Instant sampledAt, String kind) {
        return request(HttpMethod.POST, "/ingest/heartbeats", source.token(),
                Map.of("sessionId", source.id(), "seq", seq, "sentAt", TimeConfig.fixed,
                        "progress", Map.of("sampleSeq", sampleSeq, "sampledAt", sampledAt, "kind", kind)), 200);
    }

    private ConnectedHost collector(ConnectedHost host, String code) {
        var registration = request(HttpMethod.POST, host.hostPath() + "/collectors", host.admin(),
                Map.of("code", code, "name", "采集程序 " + code), 201);
        var token = registration.get("ingestToken").asText();
        var session = request(HttpMethod.POST, "/ingest/sessions", token,
                Map.of("startupId", UUID.randomUUID(), "startedAt", Instant.now()), 201);
        return new ConnectedHost(host.admin(),host.hostPath(),token,session.get("sessionId").asText());
    }

    @Test
    void collectorsAreIndependentButSimultaneousLossPrioritizesHost() throws Exception {
        var host = connectHost();
        var a = collector(host,"A");
        var b = collector(host,"B");
        var base = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        var viewer = login("duty");
        try {
            TimeConfig.fixed = base;
            pulse(host,1); pulse(a,1); pulse(b,1);
            TimeConfig.fixed = base.plusSeconds(19);
            pulse(host,2); pulse(a,2);
            request(HttpMethod.POST, "/ingest/heartbeats", a.token(),
                    Map.of("sessionId",b.id(),"sentAt",TimeConfig.fixed,"seq",2),403);
            TimeConfig.fixed = base.plusSeconds(20);
            try (var other = secondServer()) {
                var gate = new CyclicBarrier(2);
                var pool = Executors.newFixedThreadPool(2);
                try {
                    var scans = List.of(monitoring,other.getBean(HostMonitoring.class)).stream().map(scanner ->
                            pool.submit(() -> { gate.await(10,TimeUnit.SECONDS); scanner.scan(); return true; })).toList();
                    for (var scan : scans) scan.get(30,TimeUnit.SECONDS);
                } finally { pool.shutdownNow(); }
            }
            var history = request(HttpMethod.GET,"/alerts?hostId="+host.hostPath().substring(7),viewer,null,200);
            assertThat(history.path("total").asInt()).isOne();
            assertThat(history.at("/items/0/type").asText()).isEqualTo("COLLECTOR_HEARTBEAT_LOST");
            var detail = request(HttpMethod.GET,host.hostPath(),viewer,null,200);
            assertThat(detail.at("/host/state").asText()).isEqualTo("ONLINE");
            assertThat(detail.at("/collectors/0/state").asText()).isEqualTo("ONLINE");
            assertThat(detail.at("/collectors/1/state").asText()).isEqualTo("OFFLINE");
            String original = detail.at("/collectors/1/activeAlertIds/0").asText();
            assertThat(request(HttpMethod.GET,"/alerts/"+original,viewer,null,200).path("subjectId"))
                    .isEqualTo(detail.at("/collectors/1/collectorId"));
            TimeConfig.fixed = base.plusSeconds(39);
            monitoring.scan();
            detail = request(HttpMethod.GET,host.hostPath(),viewer,null,200);
            assertThat(detail.at("/host/state").asText()).isEqualTo("OFFLINE");
            assertThat(detail.at("/collectors/0/state").asText()).isEqualTo("UNCONFIRMED");
            assertThat(detail.at("/collectors/0/activeAlertIds").size()).isZero();
            assertThat(detail.at("/collectors/1/state").asText()).isEqualTo("UNCONFIRMED");
            assertThat(detail.at("/collectors/1/activeAlertIds/0").asText()).isEqualTo(original);
            pulse(b,2); pulse(host,3);
            TimeConfig.fixed = base.plusSeconds(44);
            pulse(b,3); pulse(host,4);
            TimeConfig.fixed = base.plusSeconds(49);
            pulse(b,4); pulse(host,5);
            detail = request(HttpMethod.GET,host.hostPath(),viewer,null,200);
            assertThat(detail.at("/host/state").asText()).isEqualTo("ONLINE");
            assertThat(detail.at("/collectors/0/state").asText()).isEqualTo("RESUMING");
            assertThat(detail.at("/collectors/1/state").asText()).isEqualTo("ONLINE");
            TimeConfig.fixed = base.plusMillis(68999);
            pulse(host,6); pulse(b,5);
            monitoring.scan();
            assertThat(request(HttpMethod.GET,host.hostPath(),viewer,null,200).at("/collectors/0/activeAlertIds").size()).isZero();
            TimeConfig.fixed = base.plusSeconds(69);
            monitoring.scan();
            detail = request(HttpMethod.GET,host.hostPath(),viewer,null,200);
            assertThat(detail.at("/collectors/0/state").asText()).isEqualTo("OFFLINE");
            assertThat(detail.at("/host/activeAlertCount").asInt()).isOne();
        } finally { TimeConfig.fixed = null; }
    }

    private void pulse(ConnectedHost host, long seq) {
        request(HttpMethod.POST, "/ingest/heartbeats", host.token(),
                Map.of("seq",seq,"sessionId",host.id(),"sentAt",TimeConfig.fixed), 200);
    }

    private JsonNode readHost(ConnectedHost host, String viewer) {
        return request(HttpMethod.GET, host.hostPath(), viewer, null, 200).path("host");
    }

    @Test
    void purchaserRegistersAndFindsASupplierByCodeOrName() {
        String buyer = login("buyer");
        String code = "SUP-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT);
        String name = "测试原材料供应商 " + code;
        var created = request(HttpMethod.POST, "/purchase/suppliers", buyer,
                Map.of("code", code.toLowerCase(Locale.ROOT), "name", name, "type", "原材料",
                        "creditGrade", "A", "contactName", "收货联系人", "phone", "010-12345678",
                        "address", "测试厂区", "note", "钢卷"), 201);

        assertThat(created.path("code").asText()).isEqualTo(code);
        assertThat(created.path("active").asBoolean()).isTrue();
        assertThat(created.path("version").asInt()).isEqualTo(1);
        for (String keyword : List.of(code, name)) {
            var search = org.springframework.web.util.UriUtils.encodeQueryParam(keyword, java.nio.charset.StandardCharsets.UTF_8);
            var uri = java.net.URI.create(client.getRootUri() + "/api/v1/purchase/suppliers?keyword=" + search + "&size=1");
            var headers = new HttpHeaders();
            headers.setBearerAuth(buyer);
            var response = client.exchange(uri, HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class);
            assertThat(response.getStatusCode().value()).isEqualTo(200);
            assertThat(response.getBody().path("items").get(0)).isEqualTo(created);
            assertThat(response.getBody().path("total").asInt()).isEqualTo(1);
        }
    }

    @Test
    void purchaserEditsAndDisablesASupplierWithoutOverwritingAConcurrentChange() {
        String buyer = login("buyer");
        String code = "SUP-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT);
        var input = Map.<String, Object>of("code", code, "name", "钢卷供应商", "type", "原材料", "phone", "12345");
        var created = request(HttpMethod.POST, "/purchase/suppliers", buyer, input, 201);
        var update = new java.util.HashMap<>(input);
        update.put("active", false);
        update.put("version", created.path("version").asLong());
        update.put("phone", "67890");
        String path = "/purchase/suppliers/" + created.path("supplierId").asText();
        var changed = request(HttpMethod.PUT, path, buyer, update, 200);
        assertThat(changed.path("active").asBoolean()).isFalse();
        assertThat(changed.path("phone").asText()).isEqualTo("67890");
        assertThat(changed.path("version").asLong()).isEqualTo(2);

        assertThat(request(HttpMethod.POST, "/purchase/suppliers", buyer, input, 409).path("code").asText())
                .isEqualTo("CODE_EXISTS");
        var conflict = request(HttpMethod.PUT, path, buyer, update, 409);
        assertThat(conflict.path("code").asText()).isEqualTo("SUPPLIER_VERSION_CONFLICT");
        assertThat(conflict.path("currentVersion").asLong()).isEqualTo(2);
        update.put("version", 2);
        update.put("name", "\u00A0\uFEFF");
        assertThat(request(HttpMethod.PUT, path, buyer, update, 400).path("fields").has("name")).isTrue();
        update.put("name", input.get("name"));
        update.put("active", 1);
        assertThat(request(HttpMethod.PUT, path, buyer, update, 400).path("fields").has("active")).isTrue();
        update.put("active", false);
        update.put("version", "2");
        assertThat(request(HttpMethod.PUT, path, buyer, update, 400).path("fields").has("version")).isTrue();
        assertThat(request(HttpMethod.POST, "/purchase/suppliers", buyer,
                Map.of("code", 123, "name", true, "type", 44), 400).path("fields").has("code")).isTrue();

        String filter = "/purchase/suppliers?keyword=" + code + "&active=";
        assertThat(request(HttpMethod.GET, filter + "true", buyer, null, 200).path("total").asInt()).isZero();
        assertThat(request(HttpMethod.GET, filter + "false", buyer, null, 200).path("items").get(0)).isEqualTo(changed);
        var headers = new HttpHeaders();
        headers.setBearerAuth(buyer);
        var emptyPage = client.exchange("/api/v1" + filter + "false&type={type}&page=2&size=1", HttpMethod.GET,
                new HttpEntity<>(headers), JsonNode.class, "原材料").getBody();
        assertThat(emptyPage.path("page").asInt()).isEqualTo(2);
        assertThat(emptyPage.path("total").asInt()).isEqualTo(1);
        assertThat(emptyPage.path("items")).isEmpty();
    }

    @Test
    void supplierAccessIsSeparateFromWorkshopRoles() {
        String buyer = login("buyer");
        String code = "SUP-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT);
        var input = Map.of("code", code, "name", "钢卷供应商", "type", "原材料");
        var created = request(HttpMethod.POST, "/purchase/suppliers", buyer, input, 201);
        String filter = "/purchase/suppliers?keyword=" + code;
        String path = "/purchase/suppliers/" + created.path("supplierId").asText();
        for (var username : List.of("reviewer", "receiver")) {
            String viewer = login(username);
            assertThat(request(HttpMethod.GET, filter, viewer, null, 200).path("items").get(0)).isEqualTo(created);
            request(HttpMethod.POST, "/purchase/suppliers", viewer, input, 403);
            request(HttpMethod.POST, "/purchase/suppliers", viewer, Map.of(), 403);
            request(HttpMethod.PUT, path, viewer,
                    Map.of("code", code, "name", "不应被修改", "type", "原材料", "active", false, "version", 1), 403);
        }
        for (var username : List.of("duty", "repair1")) {
            String operator = login(username);
            request(HttpMethod.GET, "/hosts", operator, null, 200);
            request(HttpMethod.GET, filter, operator, null, 403);
            request(HttpMethod.POST, "/purchase/suppliers", operator, input, 403);
        }
        request(HttpMethod.GET, filter, null, null, 401);
        request(HttpMethod.POST, "/purchase/suppliers", null, Map.of(), 401);
        request(HttpMethod.GET, "/hosts", buyer, null, 403);
        request(HttpMethod.GET, "/work-orders", buyer, null, 403);
        assertThat(request(HttpMethod.GET, filter, buyer, null, 200).path("items").get(0)).isEqualTo(created);
    }

    @Test
    void buyerEditsTwoMaterialLinesAndReviewerSeesTheSubmittedSnapshot() {
        String buyer = login("buyer");
        String department = "轧钢-" + UUID.randomUUID();
        String path = "/purchase/plans";
        var created = request(HttpMethod.POST, path, buyer, purchasePlan(department, "12.500"), 201);
        assertThat(created.path("status").asText()).isEqualTo("DRAFT");
        assertThat(created.path("number").asText()).startsWith("CG-");
        assertThat(created.path("lines")).hasSize(2);
        String detailPath = path + "/" + created.path("planId").asText();
        String firstLine = created.at("/lines/0/planLineId").asText();
        var edit = purchasePlan(department, "25.125");
        var line = new java.util.HashMap<>(Map.of("materialCode", "COIL-01", "materialName", "冷轧卷",
                "unit", "T", "quantity", "25.125", "widthMm", "1250.000", "planLineId", firstLine));
        edit.put("lines", List.of(line, Map.of("materialCode", "COIL-02", "materialName", "热轧卷", "unit", "T", "quantity", "3")));
        edit.put("version", 1);
        var edited = request(HttpMethod.PUT, detailPath, buyer, edit, 200);
        assertThat(edited.at("/lines/0/planLineId").asText()).isEqualTo(firstLine);
        assertThat(edited.at("/lines/0/quantity").asText()).isEqualTo("25.125");
        assertThat(edited.path("version").asInt()).isEqualTo(2);

        var submit = Map.of("version", 2, "requestId", UUID.randomUUID());
        var submitted = request(HttpMethod.POST, detailPath + "/submit", buyer, submit, 200);
        assertThat(submitted.path("status").asText()).isEqualTo("PENDING_REVIEW");
        assertThat(submitted.at("/submissions/0/snapshot/lines/0/quantity").asText()).isEqualTo("25.125");
        assertThat(submitted.at("/submissions/0/snapshot/lines/1/materialCode").asText()).isEqualTo("COIL-02");
        assertThat(request(HttpMethod.POST, detailPath + "/submit", buyer, submit, 200)).isEqualTo(submitted);
        assertThat(request(HttpMethod.POST, detailPath + "/submit", buyer,
                Map.of("version", 3, "requestId", submit.get("requestId")), 409).path("code").asText())
                .isEqualTo("IDEMPOTENCY_KEY_REUSED");
        edit.put("version", 3);
        request(HttpMethod.PUT, detailPath, buyer, edit, 409);

        var reviewer = login("reviewer");
        var queue = request(HttpMethod.GET, path + "?status=PENDING_REVIEW&keyword=" + created.path("number").asText(),
                reviewer, null, 200);
        assertThat(queue.path("total").asInt()).isEqualTo(1);
        assertThat(queue.at("/items/0/planId").asText()).isEqualTo(created.path("planId").asText());
        assertThat(request(HttpMethod.GET, detailPath, reviewer, null, 200)).isEqualTo(submitted);
    }

    @Test
    void invalidPurchasePlanInputDoesNotReplaceDraftAndRolesAreEnforced() {
        String buyer = login("buyer");
        var input = purchasePlan("材料车间", "2.125");
        String path = "/purchase/plans";
        var draft = request(HttpMethod.POST, path, buyer, input, 201);
        String detail = path + "/" + draft.path("planId").asText();
        for (String quantity : List.of("0", "-1", "1.0001")) {
            var invalid = purchasePlan("材料车间", quantity);
            invalid.put("version", 1);
            assertThat(request(HttpMethod.PUT, detail, buyer, invalid, 400).path("fields").has("lines[0].quantity")).isTrue();
        }
        input.put("version", 1);
        input.put("neededOn", "2026-02-30");
        assertThat(request(HttpMethod.PUT, detail, buyer, input, 400).path("fields").has("neededOn")).isTrue();
        input.put("neededOn", "2027-01-15");
        input.put("lines", List.of());
        assertThat(request(HttpMethod.PUT, detail, buyer, input, 400).path("fields").has("lines")).isTrue();
        var reviewer = login("reviewer");
        request(HttpMethod.POST, path, reviewer, Map.of(), 403);
        request(HttpMethod.PUT, detail, reviewer, input, 403);
        request(HttpMethod.POST, detail + "/submit", reviewer, Map.of("version", 1, "requestId", UUID.randomUUID()), 403);
        request(HttpMethod.GET, path, login("duty"), null, 403);
        request(HttpMethod.GET, path, null, null, 401);
        assertThat(request(HttpMethod.GET, detail, buyer, null, 200)).isEqualTo(draft);
    }

    @Test
    void purchasePlanSubmissionCommitsAtMostOneSnapshotFromTheSameVersion() throws Exception {
        String buyer = login("buyer");
        var draft = request(HttpMethod.POST, "/purchase/plans", buyer, purchasePlan("竞争验收车间", "4"), 201);
        String path = "/api/v1/purchase/plans/" + draft.path("planId").asText();
        var pool = Executors.newFixedThreadPool(2);
        try {
            var barrier = new CyclicBarrier(2);
            var first = pool.submit(() -> postTogether(client.getRootUri() + path + "/submit", buyer,
                    Map.of("version", 1, "requestId", UUID.randomUUID()), barrier));
            var second = pool.submit(() -> postTogether(client.getRootUri() + path + "/submit", buyer,
                    Map.of("version", 1, "requestId", UUID.randomUUID()), barrier));
            assertThat(List.of(first.get(10, TimeUnit.SECONDS).getStatusCode().value(),
                    second.get(10, TimeUnit.SECONDS).getStatusCode().value())).containsExactlyInAnyOrder(200, 409);
        } finally {
            pool.shutdownNow();
        }
        assertThat(request(HttpMethod.GET, path.substring("/api/v1".length()), buyer, null, 200).path("submissions")).hasSize(1);
    }

    @Test
    void oneAdministratorSessionCanOperateWorkshopAndPurchaseWithoutChangingActorIdentity() {
        var signedIn = request(HttpMethod.POST, "/auth/login", null,
                Map.of("username", "admin", "password", "integration-password"), 200);
        assertThat(signedIn.path("roles").valueStream().map(JsonNode::asText).toList())
                .containsExactly("ADMIN", "DUTY", "REPAIR", "PURCHASE_BUYER", "PURCHASE_REVIEWER", "PURCHASE_RECEIVER",
                        "WAREHOUSE_KEEPER", "COUNT_REVIEWER", "ISSUE_REVIEWER");
        String admin = signedIn.path("accessToken").asText();
        String actorId = signedIn.path("userId").asText();
        var host = connectHost();
        var base = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        try {
            var lost = loseHost(host, base);
            var order = request(HttpMethod.POST, "/alerts/" + lost + "/work-order", admin, null, 201);
            var claim = request(HttpMethod.POST, "/work-orders/" + order.path("workOrderId").asText() + "/claim",
                    admin, Map.of("version", 1), 200);
            assertThat(claim.path("assigneeId").asText()).isEqualTo(actorId);
        } finally {
            TimeConfig.fixed = null;
        }
        String code = "ALLY-" + UUID.randomUUID().toString().substring(0, 8);
        request(HttpMethod.POST, "/purchase/suppliers", admin, Map.of("code", code, "name", "统一采购验收", "type", "原材料"), 201);
        var plan = request(HttpMethod.POST, "/purchase/plans", admin, purchasePlan("统一管理车间", "7.5"), 201);
        var sent = request(HttpMethod.POST, "/purchase/plans/" + plan.path("planId").asText() + "/submit", admin,
                Map.of("version", 1, "requestId", UUID.randomUUID()), 200);
        assertThat(sent.at("/submissions/0/submittedBy").asText()).isEqualTo(actorId);
    }

    @Test
    void reviewerRejectsAndApprovesAResubmissionWithBothSnapshotsIntact() {
        String buyer = login("buyer");
        String reviewer = login("reviewer");
        String path = submittedPurchasePlan(buyer, "25.125");
        var reject = Map.of("version", 2, "requestId", UUID.randomUUID(), "decision", "REJECT", "reason", " 请复核需求量 ");
        var rejected = request(HttpMethod.POST, path + "/review", reviewer, reject, 200);
        assertThat(rejected.path("status").asText()).isEqualTo("REJECTED");
        assertThat(rejected.path("version").asInt()).isEqualTo(3);
        assertThat(rejected.at("/reviews/0/submittedVersion").asInt()).isEqualTo(2);
        assertThat(rejected.at("/reviews/0/resultVersion").asInt()).isEqualTo(3);
        assertThat(rejected.at("/reviews/0/reason").asText()).isEqualTo("请复核需求量");
        assertThat(rejected.at("/reviews/0/reviewedByName").asText()).isEqualTo("reviewer");
        assertThat(rejected.at("/reviews/0/reviewedAt").isTextual()).isTrue();

        var draft = purchasePlan("复核后的车间", "35.750");
        draft.put("version", 3);
        var edited = request(HttpMethod.PUT, path, buyer, draft, 200);
        assertThat(edited.path("status").asText()).isEqualTo("REJECTED");
        assertThat(edited.at("/lines/0/quantity").asText()).isEqualTo("35.750");
        request(HttpMethod.POST, path + "/submit", buyer, Map.of("version", 4, "requestId", UUID.randomUUID()), 200);
        var approve = Map.of("version", 5, "requestId", UUID.randomUUID(), "decision", "APPROVE");
        var approved = request(HttpMethod.POST, path + "/review", reviewer, approve, 200);
        assertThat(approved.path("status").asText()).isEqualTo("APPROVED");
        assertThat(approved.path("version").asInt()).isEqualTo(6);
        assertThat(approved.at("/submissions/0/snapshot/lines/0/quantity").asText()).isEqualTo("25.125");
        assertThat(approved.at("/submissions/1/snapshot/lines/0/quantity").asText()).isEqualTo("35.750");
        assertThat(approved.at("/approvedSnapshot/lines/0/quantity").asText()).isEqualTo("35.750");
        assertThat(approved.path("reviews")).hasSize(2);
        assertThat(approved.at("/reviews/1/decision").asText()).isEqualTo("APPROVE");
        assertThat(request(HttpMethod.POST, path + "/review", reviewer, reject, 200)).isEqualTo(rejected);
        assertThat(request(HttpMethod.POST, path + "/review", reviewer, approve, 200)).isEqualTo(approved);
        assertThat(request(HttpMethod.POST, path + "/review", reviewer,
                Map.of("version", 2, "requestId", reject.get("requestId"), "decision", "REJECT", "reason", "不同的原因"), 409)
                .path("code").asText()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        draft.put("version", 6);
        request(HttpMethod.PUT, path, buyer, draft, 409);
        assertThat(request(HttpMethod.GET, path, buyer, null, 200)).isEqualTo(approved);
    }

    @Test
    void reviewRequiresAnotherAuthorizedAccountAndAReasonForRejection() {
        String admin = login("admin");
        String reviewer = login("reviewer");
        String path = submittedPurchasePlan(admin, "7");
        var approve = Map.of("version", 2, "requestId", UUID.randomUUID(), "decision", "APPROVE");
        assertThat(request(HttpMethod.POST, path + "/review", admin, approve, 403).path("code").asText())
                .isEqualTo("PURCHASE_PLAN_SELF_REVIEW");
        request(HttpMethod.POST, path + "/review", login("buyer"), approve, 403);
        request(HttpMethod.POST, path + "/review", login("receiver"), Map.of(), 403);
        var invalid = request(HttpMethod.POST, path + "/review", reviewer,
                Map.of("version", 2, "requestId", UUID.randomUUID(), "decision", "REJECT", "reason", "\u00a0"), 400);
        assertThat(invalid.path("fields").has("reason")).isTrue();
        var current = request(HttpMethod.GET, path, reviewer, null, 200);
        assertThat(current.path("status").asText()).isEqualTo("PENDING_REVIEW");
        assertThat(current.path("reviews")).isEmpty();
        assertThat(request(HttpMethod.POST, path + "/review", reviewer, approve, 200).path("status").asText())
                .isEqualTo("APPROVED");
    }

    @Test
    void competingPurchaseReviewsSaveOnlyOneDecisionForTheSubmittedVersion() throws Exception {
        String path = submittedPurchasePlan(login("buyer"), "11");
        String reviewer = login("reviewer");
        String admin = login("admin");
        var executor = Executors.newFixedThreadPool(2);
        try {
            var barrier = new CyclicBarrier(2);
            String url = client.getRootUri() + "/api/v1" + path + "/review";
            var approved = executor.submit(() -> postTogether(url, reviewer,
                    Map.of("version", 2, "requestId", UUID.randomUUID(), "decision", "APPROVE"), barrier));
            var rejected = executor.submit(() -> postTogether(url, admin,
                    Map.of("version", 2, "requestId", UUID.randomUUID(), "decision", "REJECT", "reason", "需补规格"), barrier));
            var results = List.of(approved.get(10, TimeUnit.SECONDS), rejected.get(10, TimeUnit.SECONDS));
            assertThat(results.stream().map(result -> result.getStatusCode().value()).toList()).containsExactlyInAnyOrder(200, 409);
            var conflict = results.stream().filter(result -> result.getStatusCode().value() == 409).findFirst().orElseThrow();
            var current = request(HttpMethod.GET, path, reviewer, null, 200);
            assertThat(conflict.getBody().path("currentVersion").asInt()).isEqualTo(3);
            assertThat(conflict.getBody().path("currentStatus").asText()).isEqualTo(current.path("status").asText());
            assertThat(current.path("reviews")).hasSize(1);
            assertThat(current.path("submissions")).hasSize(1);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void contractsSplitAndCombineApprovedQuantitiesAcrossSuppliers() {
        String buyer = login("buyer");
        String reviewer = login("reviewer");
        String supplier = contractSupplier(buyer);
        String otherSupplier = contractSupplier(buyer);
        var large = approvedContractPlan(buyer, reviewer, "1000");
        String largeLine = large.at("/lines/0/planLineId").asText();
        var first = contractDraft(buyer, supplier, "600", List.of(allocation(largeLine, "600")));
        var second = contractDraft(buyer, otherSupplier, "400", List.of(allocation(largeLine, "400")));
        assertThat(readContractPlan(buyer, large).at("/lineCommitments/0/availableQuantity").asText()).isEqualTo("1000.000");
        var created = activateContract(buyer, first, 200);
        activateContract(buyer, second, 200);
        assertThat(created.at("/lines/0/allocations/0/planNumber").asText()).isEqualTo(large.path("number").asText());
        var linked = readContractPlan(buyer, large).at("/lineCommitments/0");
        assertThat(linked.path("contracts")).hasSize(2);
        assertThat(linked.path("signedQuantity").asText()).isEqualTo("1000.000");
        assertThat(linked.path("availableQuantity").asText()).isEqualTo("0.000");

        var left = approvedContractPlan(buyer, reviewer, "300");
        var right = approvedContractPlan(buyer, reviewer, "200");
        var combined = contractDraft(buyer, supplier, "500", List.of(
                allocation(left.at("/lines/0/planLineId").asText(), "300"),
                allocation(right.at("/lines/0/planLineId").asText(), "200")));
        var active = activateContract(buyer, combined, 200);
        assertThat(active.at("/lines/0/allocations")).hasSize(2);
        assertThat(active.at("/lines/0/quantity").asText()).isEqualTo("500.000");
        assertThat(readContractPlan(buyer, right).at("/lineCommitments/0/contracts/0/contractId")).isEqualTo(active.path("contractId"));
        var list = request(HttpMethod.GET, "/purchase/contracts?status=ACTIVE&planId=" + right.path("planId").asText(),
                reviewer, null, 200);
        assertThat(list.at("/items/0/contractId")).isEqualTo(active.path("contractId"));
    }

    @Test
    void contractValidatesSupplierPlanSpecificationsAndLocksAnActivatedDraft() {
        String buyer = login("buyer");
        String reviewer = login("reviewer");
        String supplier = contractSupplier(buyer);
        var approved = approvedContractPlan(buyer, reviewer, "30");
        String line = approved.at("/lines/0/planLineId").asText();
        var pendingPath = submittedPurchasePlan(buyer, "30");
        var pending = request(HttpMethod.GET, pendingPath, buyer, null, 200);
        var invalid = contractInput(supplier, "20", List.of(allocation(pending.at("/lines/0/planLineId").asText(), "20")));
        assertThat(request(HttpMethod.POST, "/purchase/contracts", buyer, invalid, 409).path("code").asText())
                .isEqualTo("PURCHASE_PLAN_NOT_APPROVED");
        request(HttpMethod.POST, pendingPath + "/review", reviewer,
                Map.of("version", 2, "requestId", UUID.randomUUID(), "decision", "REJECT", "reason", "待核对"), 200);
        request(HttpMethod.POST, "/purchase/contracts", buyer, invalid, 409);
        assertThat(request(HttpMethod.POST, "/purchase/contracts", buyer,
                contractInput(supplier, "20", List.of(allocation(line, "19"))), 400).path("fields").has("lines[0].quantity")).isTrue();
        assertThat(request(HttpMethod.POST, "/purchase/contracts", buyer,
                contractInput(supplier, "20", List.of(allocation(line, "10"),
                        allocation(approved.at("/lines/1/planLineId").asText(), "10"))), 400)
                .path("fields").has("lines[0].allocations[1].planLineId")).isTrue();
        request(HttpMethod.POST, "/purchase/contracts", reviewer, Map.of(), 403);

        var draft = contractDraft(buyer, supplier, "20", List.of(allocation(line, "20")));
        String id = draft.path("contractId").asText();
        var supplierRow = request(HttpMethod.GET, "/purchase/suppliers?keyword=" + draft.path("supplierCode").asText(),
                buyer, null, 200).at("/items/0");
        var supplierEdit = new java.util.HashMap<>(Map.<String, Object>of(
                "code", supplierRow.path("code").asText(), "name", "合同测试供应商", "type", "原材料",
                "active", false, "version", 1));
        request(HttpMethod.PUT, "/purchase/suppliers/" + supplier, buyer, supplierEdit, 200);
        assertThat(activateContract(buyer, draft, 409).path("code").asText()).isEqualTo("PURCHASE_SUPPLIER_INACTIVE");
        supplierEdit.put("active", true);
        supplierEdit.put("version", 2);
        request(HttpMethod.PUT, "/purchase/suppliers/" + supplier, buyer, supplierEdit, 200);

        var editedInput = contractInput(supplier, "22", List.of(allocation(line, "22")));
        editedInput.put("number", draft.path("number").asText());
        editedInput.put("version", 1);
        var edited = request(HttpMethod.PUT, "/purchase/contracts/" + id, buyer, editedInput, 200);
        assertThat(edited.at("/lines/0/quantity").asText()).isEqualTo("22.000");
        assertThat(edited.path("version").asInt()).isEqualTo(2);
        var activation = Map.of("version", 2, "requestId", UUID.randomUUID());
        String path = "/purchase/contracts/" + id;
        var active = request(HttpMethod.POST, path + "/activate", buyer, activation, 200);
        assertThat(active.path("activatedByName").asText()).isEqualTo("buyer");
        assertThat(active.path("activatedAt").isTextual()).isTrue();
        assertThat(request(HttpMethod.POST, path + "/activate", buyer, activation, 200)).isEqualTo(active);
        request(HttpMethod.POST, path + "/activate", buyer, Map.of("version", 3, "requestId", activation.get("requestId")), 409);
        editedInput.put("version", 3);
        assertThat(request(HttpMethod.PUT, path, buyer, editedInput, 409).path("code").asText())
                .isEqualTo("PURCHASE_CONTRACT_STATE_CONFLICT");
        editedInput.put("lines", List.of(Map.of("quantity", "23", "allocations", List.of(allocation(line, "22")))));
        request(HttpMethod.PUT, path, buyer, editedInput, 409);
    }

    @Test
    void opposedContractActivationsCannotConsumeTheSameRemainingPlanQuantity() throws Exception {
        String buyer = login("buyer");
        String reviewer = login("reviewer");
        String supplier = contractSupplier(buyer);
        var plan = approvedContractPlan(buyer, reviewer, "30");
        var allocations = List.of(allocation(plan.at("/lines/0/planLineId").asText(), "20"));
        var first = contractDraft(buyer, supplier, "20", allocations);
        var second = contractDraft(buyer, contractSupplier(buyer), "20", allocations);
        var pool = Executors.newFixedThreadPool(2);
        try (var other = secondServer()) {
            var barrier = new CyclicBarrier(2);
            var a = pool.submit(() -> postTogether(client.getRootUri() + contractActivationPath(first), buyer,
                    Map.of("version", 1, "requestId", UUID.randomUUID()), barrier));
            var b = pool.submit(() -> postTogether("http://127.0.0.1:" + other.getWebServer().getPort() + contractActivationPath(second),
                    buyer, Map.of("version", 1, "requestId", UUID.randomUUID()), barrier));
            var outcomes = List.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS));
            assertThat(outcomes.stream().map(result -> result.getStatusCode().value()).toList()).containsExactlyInAnyOrder(200, 409);
            assertThat(outcomes.stream().filter(result -> result.getStatusCode().value() == 409).findFirst().orElseThrow()
                    .getBody().path("code").asText()).isEqualTo("PURCHASE_PLAN_QUANTITY_CONFLICT");
        } finally {
            pool.shutdownNow();
        }
        assertThat(readContractPlan(buyer, plan).at("/lineCommitments/0/availableQuantity").asText()).isEqualTo("10.000");
        var states = List.of(first, second).stream().map(contract -> request(HttpMethod.GET,
                "/purchase/contracts/" + contract.path("contractId").asText(), reviewer, null, 200).path("status").asText()).toList();
        assertThat(states).containsExactlyInAnyOrder("ACTIVE", "DRAFT");
    }

    @Test
    void receiptPostsActualDistributionsAndReplaysOnlyTheSameRequest() {
        var buyer = login("buyer");
        var receiver = login("receiver");
        var reviewer = login("reviewer");
        var left = approvedContractPlan(buyer, reviewer, "300");
        var right = approvedContractPlan(buyer, reviewer, "200");
        String leftLine = left.at("/lines/0/planLineId").asText();
        String rightLine = right.at("/lines/0/planLineId").asText();
        var contract = activateContract(buyer, contractDraft(buyer, contractSupplier(buyer), "500",
                List.of(allocation(leftLine, "300"), allocation(rightLine, "200"))), 200);
        String contractPath = "/purchase/contracts/" + contract.path("contractId").asText();
        String delivery = "WB-" + UUID.randomUUID();
        var incomplete = receiptInput(contract, delivery, "350", "350", "0",
                List.of(allocation(leftLine, "300"), allocation(rightLine, "40")));
        request(HttpMethod.POST, contractPath + "/receipts", buyer, incomplete, 403);
        var draft = request(HttpMethod.POST, contractPath + "/receipts", receiver, incomplete, 201);
        String path = "/purchase/receipts/" + draft.path("receiptId").asText();
        assertThat(draft.at("/lines/0/unallocatedQuantity").asText()).isEqualTo("10.000");
        request(HttpMethod.POST, contractPath + "/receipts", receiver, incomplete, 409);
        request(HttpMethod.POST, path + "/submit", reviewer, receiptAction(1), 403);
        request(HttpMethod.POST, path + "/submit", receiver, receiptAction(1), 400);
        assertThat(request(HttpMethod.GET, contractPath, reviewer, null, 200).at("/lines/0/acceptedQuantity").asText()).isEqualTo("0.000");

        var unrelated = receiptInput(contract, delivery, "350", "350", "0", List.of(allocation(UUID.randomUUID().toString(), "350")));
        unrelated.put("version", 1);
        request(HttpMethod.PUT, path, receiver, unrelated, 400);
        var unbalanced = receiptInput(contract, delivery, "351", "350", "0",
                List.of(allocation(leftLine, "300"), allocation(rightLine, "50")));
        unbalanced.put("version", 1);
        request(HttpMethod.PUT, path, receiver, unbalanced, 200);
        request(HttpMethod.POST, path + "/submit", receiver, receiptAction(2), 400);

        var complete = receiptInput(contract, delivery, "350", "350", "0",
                List.of(allocation(leftLine, "300"), allocation(rightLine, "50")));
        complete.put("version", 2);
        request(HttpMethod.PUT, path, receiver, complete, 200);
        var action = receiptAction(3);
        var posted = request(HttpMethod.POST, path + "/submit", receiver, action, 200);
        assertThat(posted.path("status").asText()).isEqualTo("POSTED");
        assertThat(posted.path("history").size()).isEqualTo(1);
        assertThat(request(HttpMethod.POST, path + "/submit", receiver, action, 200)).isEqualTo(posted);
        assertThat(request(HttpMethod.POST, path + "/submit", receiver,
                Map.of("version", 4, "requestId", action.get("requestId")), 409).path("code").asText()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        var progress = request(HttpMethod.GET, contractPath, reviewer, null, 200);
        assertThat(progress.at("/lines/0/acceptedQuantity").asText()).isEqualTo("350.000");
        assertThat(progress.at("/lines/0/acceptedCoilCount").asLong()).isEqualTo(20);
        assertThat(progress.at("/lines/0/coilCountComplete").asBoolean()).isTrue();
        assertThat(progress.at("/recentReceipts/0/deliveryNo").asText()).isEqualTo(delivery);
        assertThat(progress.path("version").asLong()).isEqualTo(contract.path("version").asLong() + 1);
        assertThat(readContractPlan(buyer, left).at("/lineCommitments/0/acceptedQuantity").asText()).isEqualTo("300.000");
        var rightProgress = readContractPlan(buyer, right).at("/lineCommitments/0");
        assertThat(rightProgress.path("acceptedQuantity").asText()).isEqualTo("50.000");
        assertThat(rightProgress.path("signedOutstandingQuantity").asText()).isEqualTo("150.000");
        var listRow = request(HttpMethod.GET, "/purchase/receipts?status=POSTED&contractId=" + contract.path("contractId").asText(),
                reviewer, null, 200).at("/items/0");
        assertThat(listRow.path("deliveryNo").asText()).isEqualTo(delivery);
        assertThat(listRow.at("/quantities/0/unit").asText()).isEqualTo("T");
        assertThat(listRow.at("/quantities/0/acceptedQuantity").asText()).isEqualTo("350.000");
        assertThat(listRow.at("/quantities/0/acceptedCoilCount").asLong()).isEqualTo(20);
        assertThat(request(HttpMethod.GET, path, reviewer, null, 200)).isEqualTo(posted);

        var overflow = request(HttpMethod.POST, contractPath + "/receipts", receiver,
                receiptInput(contract, "WB-" + UUID.randomUUID(), "1", "1", "0", List.of(allocation(leftLine, "1"))), 201);
        String overflowPath = "/purchase/receipts/" + overflow.path("receiptId").asText();
        var pending = request(HttpMethod.POST, overflowPath + "/submit", receiver, receiptAction(1), 200);
        assertThat(pending.path("status").asText()).isEqualTo("PENDING_REVIEW");
        assertThat(pending.at("/pendingReview/overages").size()).isEqualTo(1);
        assertThat(pending.at("/pendingReview/overages/0/planLineId").asText()).isEqualTo(leftLine);
        var decision = receiptReview(pending, "REJECT", "请收货员核对这条计划的实际分配");
        var rejected = request(HttpMethod.POST, overflowPath + "/review", buyer, decision, 200);
        assertThat(rejected.path("status").asText()).isEqualTo("NEEDS_ACTION");
        assertThat(rejected.at("/history/1/snapshot/review/reason").asText()).isEqualTo(decision.get("reason"));
        assertThat(request(HttpMethod.GET, "/purchase/receipts?status=NEEDS_ACTION&contractId=" + contract.path("contractId").asText(),
                reviewer, null, 200).at("/items/0/receiptId").asText()).isEqualTo(overflow.path("receiptId").asText());
        assertThat(request(HttpMethod.GET, contractPath, reviewer, null, 200).at("/lines/0/acceptedQuantity").asText()).isEqualTo("350.000");
    }

    @Test
    void buyerConfirmsTheEntireExcessBatchAndAuditRetainsItsOriginalProjection() {
        var buyer = login("buyer");
        var receiver = login("receiver");
        var reviewer = login("reviewer");
        var left = approvedContractPlan(buyer, reviewer, "300");
        var right = approvedContractPlan(buyer, reviewer, "200");
        String leftLine = left.at("/lines/0/planLineId").asText();
        String rightLine = right.at("/lines/0/planLineId").asText();
        var contract = activateContract(buyer, contractDraft(buyer, contractSupplier(buyer), "500",
                List.of(allocation(leftLine, "300"), allocation(rightLine, "200"))), 200);
        String contractPath = "/purchase/contracts/" + contract.path("contractId").asText();
        var first = request(HttpMethod.POST, contractPath + "/receipts", receiver, receiptInput(contract, "FIRST",
                "480", "480", "0", List.of(allocation(leftLine, "290"), allocation(rightLine, "190"))), 201);
        request(HttpMethod.POST, "/purchase/receipts/" + first.path("receiptId").asText() + "/submit", receiver, receiptAction(1), 200);
        var next = request(HttpMethod.POST, contractPath + "/receipts", receiver, receiptInput(contract, "EXCESS",
                "25", "25", "0", List.of(allocation(leftLine, "15"), allocation(rightLine, "10"))), 201);
        String path = "/purchase/receipts/" + next.path("receiptId").asText();
        var submit = receiptAction(1);
        var pending = request(HttpMethod.POST, path + "/submit", receiver, submit, 200);
        assertThat(pending.path("status").asText()).isEqualTo("PENDING_REVIEW");
        assertThat(pending.at("/pendingReview/overages").size()).isEqualTo(2);
        var contractOverage = pending.at("/pendingReview/overages/0");
        assertThat(contractOverage.path("acceptedQuantity").asText()).isEqualTo("480.000");
        assertThat(contractOverage.path("proposedQuantity").asText()).isEqualTo("25.000");
        assertThat(contractOverage.path("projectedQuantity").asText()).isEqualTo("505.000");
        assertThat(contractOverage.path("excessQuantity").asText()).isEqualTo("5.000");
        assertThat(request(HttpMethod.GET, "/purchase/receipts?status=PENDING_REVIEW&contractId=" + contract.path("contractId").asText(),
                buyer, null, 200).path("total").asLong()).isEqualTo(1);
        assertThat(readContractPlan(buyer, right).at("/lineCommitments/0/acceptedQuantity").asText()).isEqualTo("190.000");
        var unchanged = request(HttpMethod.GET, contractPath, receiver, null, 200);
        assertThat(unchanged.at("/lines/0/acceptedQuantity").asText()).isEqualTo("480.000");
        var decision = receiptReview(pending, "ACCEPT", "按实际过磅量整批接收");
        request(HttpMethod.POST, path + "/review", receiver, decision, 403);
        request(HttpMethod.POST, path + "/review", reviewer, decision, 403);
        var blank = new java.util.HashMap<>(decision);
        blank.put("reason", " ");
        request(HttpMethod.POST, path + "/review", buyer, blank, 400);
        var accepted = request(HttpMethod.POST, path + "/review", buyer, decision, 200);
        assertThat(accepted.path("status").asText()).isEqualTo("POSTED");
        assertThat(accepted.path("history").size()).isEqualTo(2);
        assertThat(accepted.at("/history/1/actorName").asText()).isEqualTo("buyer");
        assertThat(accepted.at("/history/1/snapshot/review/decision").asText()).isEqualTo("ACCEPT");
        assertThat(accepted.at("/history/0/snapshot/lines/0/allocations/1/quantity").asText()).isEqualTo("10.000");
        assertThat(request(HttpMethod.POST, path + "/review", buyer, decision, 200)).isEqualTo(accepted);
        assertThat(request(HttpMethod.POST, path + "/submit", receiver, submit, 200)).isEqualTo(pending);
        var modified = new java.util.HashMap<>(decision);
        modified.put("decision", "REJECT");
        assertThat(request(HttpMethod.POST, path + "/review", buyer, modified, 409).path("code").asText())
                .isEqualTo("IDEMPOTENCY_KEY_REUSED");
        var progress = request(HttpMethod.GET, contractPath, receiver, null, 200);
        assertThat(progress.path("version").asLong()).isEqualTo(unchanged.path("version").asLong() + 1);
        assertThat(progress.at("/receiptProgress/0/acceptedQuantity").asText()).isEqualTo("505.000");
        assertThat(progress.at("/receiptProgress/0/excessQuantity").asText()).isEqualTo("5.000");
        assertThat(readContractPlan(buyer, left).at("/lineCommitments/0/acceptedQuantity").asText()).isEqualTo("305.000");
        assertThat(readContractPlan(buyer, right).at("/lineCommitments/0/acceptedQuantity").asText()).isEqualTo("200.000");
    }

    @Test
    void receiptsSerializeRemainingCapacityAndRollBackWhenHistoryFails() throws Exception {
        var buyer = login("buyer");
        var receiver = login("receiver");
        var plan = approvedContractPlan(buyer, login("reviewer"), "20");
        String line = plan.at("/lines/0/planLineId").asText();
        var contract = activateContract(buyer, contractDraft(buyer, contractSupplier(buyer), "20", List.of(allocation(line, "20"))), 200);
        String prefix = "/purchase/contracts/" + contract.path("contractId").asText();
        var paths = List.of(1, 2).stream().map(index -> "/purchase/receipts/" + request(HttpMethod.POST, prefix + "/receipts", receiver,
                receiptInput(contract, "WB-" + index, "15", "15", "0", List.of(allocation(line, "15"))), 201).path("receiptId").asText()).toList();
        var pool = Executors.newFixedThreadPool(2);
        try (var other = secondServer()) {
            var gate = new CyclicBarrier(2);
            var endpoints = List.of(client.getRootUri(), "http://127.0.0.1:" + other.getWebServer().getPort());
            var jobs = java.util.stream.IntStream.range(0, 2).mapToObj(index -> pool.submit(() -> {
                var headers = new HttpHeaders();
                headers.setBearerAuth(receiver);
                gate.await(10, TimeUnit.SECONDS);
                return client.exchange(endpoints.get(index) + "/api/v1" + paths.get(index) + "/submit", HttpMethod.POST,
                        new HttpEntity<>(receiptAction(1), headers), JsonNode.class);
            })).toList();
            var results = List.of(jobs.get(0).get(30, TimeUnit.SECONDS), jobs.get(1).get(30, TimeUnit.SECONDS));
            assertThat(results).allSatisfy(result -> assertThat(result.getStatusCode().value()).isEqualTo(200));
            assertThat(results.stream().map(result -> result.getBody().path("status").asText()).toList())
                    .containsExactlyInAnyOrder("POSTED", "PENDING_REVIEW");
        } finally {
            pool.shutdownNow();
        }
        var pending = paths.stream().map(path -> request(HttpMethod.GET, path, buyer, null, 200))
                .filter(receipt -> "PENDING_REVIEW".equals(receipt.path("status").asText())).findFirst().orElseThrow();
        var saved = request(HttpMethod.POST, prefix + "/receipts", receiver,
                receiptInput(contract, "WB-FAILURE", "5", "5", "0", List.of(allocation(line, "5"))), 201);
        String id = saved.path("receiptId").asText();
        String remainingDraft = "/purchase/receipts/" + id;
        // Reserve the next history version to force a database failure after the state and contract updates.
        jdbc.sql("""
                INSERT INTO purchase_receipt_action(receipt_id, action, actor_id, request_id, requested_version,
                    result_version, occurred_at, snapshot)
                VALUES (?, 'TEST', ?, ?, 1, 2, UTC_TIMESTAMP(6), '{}')
                """).params(id, UUID.randomUUID().toString(), UUID.randomUUID().toString()).update();
        var action = receiptAction(1);
        try {
            request(HttpMethod.POST, remainingDraft + "/submit", receiver, action, 500);
            var rolledBack = request(HttpMethod.GET, remainingDraft, receiver, null, 200);
            assertThat(rolledBack.path("status").asText()).isEqualTo("DRAFT");
            assertThat(rolledBack.path("version").asLong()).isEqualTo(1);
            assertThat(rolledBack.path("history").isEmpty()).isTrue();
            assertThat(rolledBack.at("/lines/0/allocations/0/quantity").asText()).isEqualTo("5.000");
            var rolledBackContract = request(HttpMethod.GET, prefix, receiver, null, 200);
            assertThat(rolledBackContract.at("/lines/0/acceptedQuantity").asText()).isEqualTo("15.000");
            assertThat(rolledBackContract.path("version").asLong()).isEqualTo(contract.path("version").asLong() + 1);
            assertThat(readContractPlan(buyer, plan).at("/lineCommitments/0/acceptedQuantity").asText()).isEqualTo("15.000");
        } finally {
            jdbc.sql("DELETE FROM purchase_receipt_action WHERE receipt_id = ? AND action = 'TEST'").param(id).update();
        }
        request(HttpMethod.POST, remainingDraft + "/submit", receiver, action, 200);
        assertThat(request(HttpMethod.GET, prefix, receiver, null, 200).at("/lines/0/acceptedQuantity").asText()).isEqualTo("20.000");
        String pendingPath = "/purchase/receipts/" + pending.path("receiptId").asText();
        var stale = request(HttpMethod.POST, pendingPath + "/review", buyer, receiptReview(pending, "ACCEPT", "重新核对"), 409);
        assertThat(stale.path("code").asText()).isEqualTo("PURCHASE_RECEIPT_CONTRACT_CHANGED");
        var refreshed = request(HttpMethod.GET, pendingPath, buyer, null, 200);
        assertThat(refreshed.at("/pendingReview/overages/0/projectedQuantity").asText()).isEqualTo("35.000");
        assertThat(refreshed.at("/history/0/snapshot/reviewContext/overages/0/projectedQuantity").asText()).isEqualTo("30.000");
        request(HttpMethod.POST, pendingPath + "/review", buyer, receiptReview(refreshed, "ACCEPT", "核对最新余量后整批收货"), 200);
        assertThat(request(HttpMethod.GET, prefix, receiver, null, 200).at("/lines/0/acceptedQuantity").asText()).isEqualTo("35.000");
    }

    @Test
    void receiverResubmitsTheOriginalWeighSlipWithOnlyTheAcceptedWeightPosted() {
        var buyer = login("buyer");
        var receiver = login("receiver");
        var plan = approvedContractPlan(buyer, login("reviewer"), "500");
        String line = plan.at("/lines/0/planLineId").asText();
        var contract = activateContract(buyer, contractDraft(buyer, contractSupplier(buyer), "500",
                List.of(allocation(line, "500"))), 200);
        String prefix = "/purchase/contracts/" + contract.path("contractId").asText();
        submitReceiptDraft(prefix, receiver, receiptInput(contract, "FIRST", "480", "480", "0", List.of(allocation(line, "480"))));
        var pending = submitReceiptDraft(prefix, receiver, receiptInput(contract, "REJECTED", "25", "25", "0", List.of(allocation(line, "25"))));
        String path = "/purchase/receipts/" + pending.path("receiptId").asText();
        var rejected = request(HttpMethod.POST, path + "/review", buyer, receiptReview(pending, "REJECT", "请退回多送的部分"), 200);
        long version = rejected.path("version").asLong();
        var valid = receiptReturnInput(contract, "REJECTED", "25", "20", "5", "供应商带回超送的 5 吨", List.of(allocation(line, "20")), version);
        request(HttpMethod.PUT, path, buyer, valid, 403);
        var changedNumber = new java.util.HashMap<>(valid);
        changedNumber.put("deliveryNo", "OTHER");
        assertThat(request(HttpMethod.PUT, path, receiver, changedNumber, 400).path("fields").has("deliveryNo")).isTrue();
        var changedTime = new java.util.HashMap<>(valid);
        changedTime.put("arrivedAt", "2027-01-18T14:06:00+08:00");
        assertThat(request(HttpMethod.PUT, path, receiver, changedTime, 400).path("fields").has("arrivedAt")).isTrue();
        var changedWeight = receiptReturnInput(contract, "REJECTED", "24", "20", "4", "核对", List.of(allocation(line, "20")), version);
        assertThat(request(HttpMethod.PUT, path, receiver, changedWeight, 400).path("fields").has("lines[0].weighedQuantity")).isTrue();
        assertThat(request(HttpMethod.GET, path, receiver, null, 200).path("version").asLong()).isEqualTo(version);

        var invalid = List.of(
                receiptReturnInput(contract, "REJECTED", "25", "20", "4", "核对", List.of(allocation(line, "20")), version),
                receiptReturnInput(contract, "REJECTED", "25", "20", "5", null, List.of(allocation(line, "20")), version + 1),
                receiptReturnInput(contract, "REJECTED", "25", "20", "5", "核对", List.of(allocation(line, "19")), version + 2));
        var fields = List.of("lines[0].acceptedQuantity", "lines[0].returnReason", "lines[0].allocations");
        for (int index = 0; index < invalid.size(); index++) {
            var saved = request(HttpMethod.PUT, path, receiver, invalid.get(index), 200);
            assertThat(saved.path("status").asText()).isEqualTo("NEEDS_ACTION");
            var error = request(HttpMethod.POST, path + "/submit", receiver, receiptAction(saved.path("version").asLong()), 400);
            assertThat(error.path("fields").has(fields.get(index))).isTrue();
        }
        assertThat(request(HttpMethod.GET, prefix, receiver, null, 200).at("/receiptProgress/0/acceptedQuantity").asText()).isEqualTo("480.000");
        var corrected = new java.util.HashMap<>(valid);
        corrected.put("version", version + 3);
        var saved = request(HttpMethod.PUT, path, receiver, corrected, 200);
        var action = receiptAction(saved.path("version").asLong());
        var posted = request(HttpMethod.POST, path + "/submit", receiver, action, 200);
        assertThat(posted.path("receiptId").asText()).isEqualTo(rejected.path("receiptId").asText());
        assertThat(posted.path("arrivedAt").asText()).isEqualTo(rejected.path("arrivedAt").asText());
        assertThat(posted.path("deliveryNo").asText()).isEqualTo("REJECTED");
        assertThat(posted.path("status").asText()).isEqualTo("POSTED");
        assertThat(posted.path("history").size()).isEqualTo(3);
        assertThat(posted.at("/history/0/snapshot/lines/0/acceptedQuantity").asText()).isEqualTo("25.000");
        assertThat(posted.at("/history/1/snapshot/review/reason").asText()).isEqualTo("请退回多送的部分");
        assertThat(posted.at("/history/2/snapshot/lines/0/returnedQuantity").asText()).isEqualTo("5.000");
        assertThat(posted.at("/history/2/snapshot/lines/0/returnReason").asText()).isEqualTo("供应商带回超送的 5 吨");
        assertThat(request(HttpMethod.POST, path + "/submit", receiver, action, 200)).isEqualTo(posted);
        assertThat(request(HttpMethod.GET, prefix, buyer, null, 200).at("/receiptProgress/0/acceptedQuantity").asText()).isEqualTo("500.000");
        assertThat(readContractPlan(buyer, plan).at("/lineCommitments/0/acceptedQuantity").asText()).isEqualTo("500.000");
    }

    @Test
    void rejectedReceiptUsesLatestCapacityOnResubmissionAndWholeReturnAddsNothing() {
        var buyer = login("buyer");
        var receiver = login("receiver");
        var plan = approvedContractPlan(buyer, login("reviewer"), "500");
        String line = plan.at("/lines/0/planLineId").asText();
        var contract = activateContract(buyer, contractDraft(buyer, contractSupplier(buyer), "500", List.of(allocation(line, "500"))), 200);
        String prefix = "/purchase/contracts/" + contract.path("contractId").asText();
        submitReceiptDraft(prefix, receiver, receiptInput(contract, "FIRST", "480", "480", "0", List.of(allocation(line, "480"))));
        var pending = submitReceiptDraft(prefix, receiver, receiptInput(contract, "RETURN", "25", "25", "0", List.of(allocation(line, "25"))));
        String path = "/purchase/receipts/" + pending.path("receiptId").asText();
        var rejected = request(HttpMethod.POST, path + "/review", buyer, receiptReview(pending, "REJECT", "重新核对实收"), 200);
        var saved = request(HttpMethod.PUT, path, receiver, receiptReturnInput(contract, "RETURN", "25", "20", "5",
                "试退 5 吨", List.of(allocation(line, "20")), rejected.path("version").asLong()), 200);
        submitReceiptDraft(prefix, receiver, receiptInput(contract, "INTERIM", "2", "2", "0", List.of(allocation(line, "2"))));
        var pendingAgain = request(HttpMethod.POST, path + "/submit", receiver, receiptAction(saved.path("version").asLong()), 200);
        assertThat(pendingAgain.path("status").asText()).isEqualTo("PENDING_REVIEW");
        assertThat(pendingAgain.at("/pendingReview/overages/0/projectedQuantity").asText()).isEqualTo("502.000");
        assertThat(pendingAgain.at("/pendingReview/overages/0/excessQuantity").asText()).isEqualTo("2.000");
        var rejectedAgain = request(HttpMethod.POST, path + "/review", buyer, receiptReview(pendingAgain, "REJECT", "供应商带回整批"), 200);
        var full = request(HttpMethod.PUT, path, receiver, receiptReturnInput(contract, "RETURN", "25", "0", "25", "整批拉回",
                List.of(), rejectedAgain.path("version").asLong()), 200);
        var action = receiptAction(full.path("version").asLong());
        var returned = request(HttpMethod.POST, path + "/submit", receiver, action, 200);
        assertThat(returned.path("status").asText()).isEqualTo("RETURNED");
        assertThat(returned.path("history").size()).isEqualTo(5);
        assertThat(returned.at("/lines/0/allocations").isEmpty()).isTrue();
        assertThat(returned.at("/history/4/snapshot/lines/0/returnedQuantity").asText()).isEqualTo("25.000");
        assertThat(request(HttpMethod.POST, path + "/submit", receiver, action, 200)).isEqualTo(returned);
        assertThat(request(HttpMethod.GET, prefix, buyer, null, 200).at("/receiptProgress/0/acceptedQuantity").asText()).isEqualTo("482.000");
        assertThat(readContractPlan(buyer, plan).at("/lineCommitments/0/acceptedQuantity").asText()).isEqualTo("482.000");
    }

    @Test
    void shortClosureKeepsOriginalContractAndLetsOnlyTheUnreceivedAmountBeRepurchased() {
        var buyer = login("buyer");
        var reviewer = login("reviewer");
        var receiver = login("receiver");
        var plan = approvedContractPlan(buyer, reviewer, "500");
        String line = plan.at("/lines/0/planLineId").asText();
        var contract = activateContract(buyer, contractDraft(buyer, contractSupplier(buyer), "500", List.of(allocation(line, "500"))), 200);
        String id = contract.path("contractId").asText();
        String path = "/purchase/contracts/" + id;
        var arrived = request(HttpMethod.POST, path + "/receipts", receiver,
                receiptInput(contract, "ARRIVED", "492", "492", "0", List.of(allocation(line, "492"))), 201);
        String arrivedPath = "/purchase/receipts/" + arrived.path("receiptId").asText() + "/submit";
        var receiptAction = receiptAction(1);
        var posted = request(HttpMethod.POST, arrivedPath, receiver, receiptAction, 200);
        var lateDraftInput = receiptInput(contract, "OLD-DRAFT", "8", "8", "0", List.of(allocation(line, "8")));
        var late = request(HttpMethod.POST, path + "/receipts", receiver, lateDraftInput, 201);
        var active = request(HttpMethod.GET, path, reviewer, null, 200);
        long version = active.path("version").asLong();
        assertThat(readContractPlan(buyer, plan).at("/lineCommitments/0/availableQuantity").asText()).isEqualTo("0.000");
        request(HttpMethod.POST, path + "/close", receiver, closeAction(version, "供应商不再交付"), 403);
        assertThat(request(HttpMethod.POST, path + "/close", buyer, closeAction(version, null), 400).path("fields").has("reason")).isTrue();

        var action = closeAction(version, "供应商确认剩余 8 吨不再发货");
        var closed = request(HttpMethod.POST, path + "/close", buyer, action, 200);
        assertThat(closed.path("status").asText()).isEqualTo("CLOSED");
        assertThat(closed.at("/closure/type").asText()).isEqualTo("SHORT");
        assertThat(closed.at("/closure/reason").asText()).isEqualTo(action.get("reason"));
        assertThat(closed.at("/closure/closedByName").asText()).isEqualTo("buyer");
        assertThat(Instant.parse(closed.at("/closure/closedAt").asText())).isNotNull();
        assertThat(closed.at("/closure/requestedVersion").asLong()).isEqualTo(version);
        assertThat(closed.at("/closure/resultVersion").asLong()).isEqualTo(version + 1);
        assertThat(closed.at("/receiptProgress/0/signedQuantity").asText()).isEqualTo("500.000");
        assertThat(closed.at("/receiptProgress/0/acceptedQuantity").asText()).isEqualTo("492.000");
        assertThat(closed.at("/receiptProgress/0/outstandingQuantity").asText()).isEqualTo("8.000");
        assertThat(request(HttpMethod.GET, "/purchase/contracts?status=CLOSED&planId=" + plan.path("planId").asText(),
                reviewer, null, 200).at("/items/0/contractId").asText()).isEqualTo(id);
        assertThat(request(HttpMethod.GET, path, reviewer, null, 200)).isEqualTo(closed);
        var changed = new java.util.HashMap<>(action);
        changed.put("reason", "另一个原因");
        assertThat(request(HttpMethod.POST, path + "/close", buyer, changed, 409).path("code").asText()).isEqualTo("IDEMPOTENCY_KEY_REUSED");

        request(HttpMethod.POST, path + "/receipts", receiver, lateDraftInput, 409);
        request(HttpMethod.POST, "/purchase/receipts/" + late.path("receiptId").asText() + "/submit", receiver, receiptAction(1), 409);
        assertThat(request(HttpMethod.POST, arrivedPath, receiver, receiptAction, 200)).isEqualTo(posted);
        var commitment = readContractPlan(buyer, plan).at("/lineCommitments/0");
        assertThat(commitment.path("availableQuantity").asText()).isEqualTo("8.000");
        assertThat(commitment.path("signedOutstandingQuantity").asText()).isEqualTo("0.000");
        assertThat(commitment.path("acceptedQuantity").asText()).isEqualTo("492.000");
        String supplier = contractSupplier(buyer);
        activateContract(buyer, contractDraft(buyer, supplier, "9", List.of(allocation(line, "9"))), 409);
        activateContract(buyer, contractDraft(buyer, supplier, "8", List.of(allocation(line, "8"))), 200);
        assertThat(readContractPlan(buyer, plan).at("/lineCommitments/0/availableQuantity").asText()).isEqualTo("0.000");
        assertThat(request(HttpMethod.POST, path + "/close", buyer, action, 200)).isEqualTo(closed);
    }

    @Test
    void unresolvedReceiptsBlockClosureUntilTheContractCanBeClosedAsFulfilled() {
        var buyer = login("buyer");
        var receiver = login("receiver");
        var plan = approvedContractPlan(buyer, login("reviewer"), "10");
        String line = plan.at("/lines/0/planLineId").asText();
        var contract = activateContract(buyer, contractDraft(buyer, contractSupplier(buyer), "10", List.of(allocation(line, "10"))), 200);
        String path = "/purchase/contracts/" + contract.path("contractId").asText();
        submitReceiptDraft(path, receiver, receiptInput(contract, "FIRST", "9", "9", "0", List.of(allocation(line, "9"))));
        var pending = submitReceiptDraft(path, receiver, receiptInput(contract, "PENDING", "2", "2", "0", List.of(allocation(line, "2"))));
        String receiptPath = "/purchase/receipts/" + pending.path("receiptId").asText();
        long current = pending.at("/pendingReview/contractVersion").asLong();
        var attempt = closeAction(current, "供应商不再送货");
        var blocked = request(HttpMethod.POST, path + "/close", buyer, attempt, 409);
        assertThat(blocked.path("code").asText()).isEqualTo("PURCHASE_CONTRACT_UNRESOLVED_RECEIPT");
        assertThat(blocked.path("receiptId").asText()).isEqualTo(pending.path("receiptId").asText());
        assertThat(blocked.path("receiptStatus").asText()).isEqualTo("PENDING_REVIEW");
        var rejected = request(HttpMethod.POST, receiptPath + "/review", buyer, receiptReview(pending, "REJECT", "退回多出的 1 吨"), 200);
        assertThat(request(HttpMethod.POST, path + "/close", buyer, attempt, 409).path("receiptStatus").asText()).isEqualTo("NEEDS_ACTION");
        var handled = request(HttpMethod.PUT, receiptPath, receiver, receiptReturnInput(contract, "PENDING", "2", "1", "1",
                "多出的 1 吨已退回", List.of(allocation(line, "1")), rejected.path("version").asLong()), 200);
        request(HttpMethod.POST, receiptPath + "/submit", receiver, receiptAction(handled.path("version").asLong()), 200);
        var finished = request(HttpMethod.POST, path + "/close", buyer, closeAction(current + 1, null), 200);
        assertThat(finished.at("/closure/type").asText()).isEqualTo("FULFILLED");
        assertThat(finished.at("/closure/reason").isNull()).isTrue();
        assertThat(finished.at("/receiptProgress/0/outstandingQuantity").asText()).isEqualTo("0.000");
        assertThat(readContractPlan(buyer, plan).at("/lineCommitments/0/availableQuantity").asText()).isEqualTo("0.000");
    }

    @Test
    void concurrentContractClosureAndReceiptCommitUseOneLockedVersion() throws Exception {
        var buyer = login("buyer");
        var receiver = login("receiver");
        var plan = approvedContractPlan(buyer, login("reviewer"), "20");
        String line = plan.at("/lines/0/planLineId").asText();
        var contract = activateContract(buyer, contractDraft(buyer, contractSupplier(buyer), "20", List.of(allocation(line, "20"))), 200);
        String path = "/purchase/contracts/" + contract.path("contractId").asText();
        submitReceiptDraft(path, receiver, receiptInput(contract, "FIRST", "15", "15", "0", List.of(allocation(line, "15"))));
        var draft = request(HttpMethod.POST, path + "/receipts", receiver,
                receiptInput(contract, "LAST", "5", "5", "0", List.of(allocation(line, "5"))), 201);
        String receiptPath = "/purchase/receipts/" + draft.path("receiptId").asText();
        long version = request(HttpMethod.GET, path, buyer, null, 200).path("version").asLong();
        var pool = Executors.newFixedThreadPool(2);
        try (var other = secondServer()) {
            var gate = new CyclicBarrier(2);
            var close = pool.submit(() -> {
                var headers = new HttpHeaders();
                headers.setBearerAuth(buyer);
                gate.await(10, TimeUnit.SECONDS);
                return client.exchange(client.getRootUri() + "/api/v1" + path + "/close", HttpMethod.POST,
                        new HttpEntity<>(closeAction(version, "供应商通知停止交货"), headers), JsonNode.class);
            });
            var submit = pool.submit(() -> {
                var headers = new HttpHeaders();
                headers.setBearerAuth(receiver);
                gate.await(10, TimeUnit.SECONDS);
                return client.exchange("http://127.0.0.1:" + other.getWebServer().getPort() + "/api/v1" + receiptPath + "/submit",
                        HttpMethod.POST, new HttpEntity<>(receiptAction(1), headers), JsonNode.class);
            });
            var outcome = close.get(30, TimeUnit.SECONDS);
            var receipt = submit.get(30, TimeUnit.SECONDS);
            assertThat(List.of(outcome.getStatusCode().value(), receipt.getStatusCode().value())).containsExactlyInAnyOrder(200, 409);
            var current = request(HttpMethod.GET, path, buyer, null, 200);
            var planLine = readContractPlan(buyer, plan).at("/lineCommitments/0");
            if (outcome.getStatusCode().value() == 200) {
                assertThat(current.at("/closure/type").asText()).isEqualTo("SHORT");
                assertThat(current.at("/receiptProgress/0/acceptedQuantity").asText()).isEqualTo("15.000");
                assertThat(planLine.path("availableQuantity").asText()).isEqualTo("5.000");
                assertThat(request(HttpMethod.GET, receiptPath, receiver, null, 200).path("status").asText()).isEqualTo("DRAFT");
            } else {
                assertThat(outcome.getBody().path("code").asText()).isEqualTo("PURCHASE_CONTRACT_STATE_CONFLICT");
                assertThat(current.path("status").asText()).isEqualTo("ACTIVE");
                assertThat(current.at("/receiptProgress/0/acceptedQuantity").asText()).isEqualTo("20.000");
                assertThat(planLine.path("availableQuantity").asText()).isEqualTo("0.000");
                var finished = request(HttpMethod.POST, path + "/close", buyer, closeAction(current.path("version").asLong(), null), 200);
                assertThat(finished.at("/closure/type").asText()).isEqualTo("FULFILLED");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void reversalRemovesTheWholePostedBatchAndOnlyTheCorrectedVersionCounts() {
        var buyer = login("buyer");
        var reviewer = login("reviewer");
        var receiver = login("receiver");
        var left = approvedContractPlan(buyer, reviewer, "60");
        var right = approvedContractPlan(buyer, reviewer, "40");
        String leftLine = left.at("/lines/0/planLineId").asText();
        String rightLine = right.at("/lines/0/planLineId").asText();
        var contract = activateContract(buyer, contractDraft(buyer, contractSupplier(buyer), "100",
                List.of(allocation(leftLine, "60"), allocation(rightLine, "40"))), 200);
        String contractPath = "/purchase/contracts/" + contract.path("contractId").asText();
        var posted = submitReceiptDraft(contractPath, receiver, receiptInput(contract, "CORRECT", "53", "53", "0",
                List.of(allocation(leftLine, "33"), allocation(rightLine, "20"))));
        String path = "/purchase/receipts/" + posted.path("receiptId").asText();
        long original = posted.path("version").asLong();
        var attempt = closeAction(original, "原磅单录入时数字写反");
        request(HttpMethod.POST, path + "/reverse", receiver, attempt, 403);
        request(HttpMethod.POST, path + "/reverse", buyer, receiptAction(original), 400);
        request(HttpMethod.POST, path + "/reverse", buyer, closeAction(original - 1, "旧版本"), 409);
        var reversed = request(HttpMethod.POST, path + "/reverse", buyer, attempt, 200);
        assertThat(reversed.path("status").asText()).isEqualTo("PENDING_CORRECTION");
        assertThat(reversed.path("version").asLong()).isEqualTo(original + 1);
        assertThat(reversed.at("/lastReversal/originalVersion").asLong()).isEqualTo(original);
        assertThat(reversed.at("/lastReversal/contractProgress/0/acceptedQuantity").asText()).isEqualTo("0.000");
        assertThat(reversed.at("/history/1/snapshot/lines/0/allocations/0/quantity").asText()).isEqualTo("33.000");
        assertThat(reversed.at("/history/1/snapshot/reversal/reason").asText()).isEqualTo(attempt.get("reason"));
        assertThat(request(HttpMethod.POST, path + "/reverse", buyer, attempt, 200)).isEqualTo(reversed);
        var changed = new java.util.HashMap<>(attempt);
        changed.put("reason", "另一个撤销原因");
        assertThat(request(HttpMethod.POST, path + "/reverse", buyer, changed, 409).path("code").asText()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        assertThat(readContractPlan(buyer, left).at("/lineCommitments/0/acceptedQuantity").asText()).isEqualTo("0.000");
        assertThat(readContractPlan(buyer, right).at("/lineCommitments/0/signedOutstandingQuantity").asText()).isEqualTo("40.000");
        var open = request(HttpMethod.GET, contractPath, buyer, null, 200);
        assertThat(open.at("/lines/0/acceptedCoilCount").isNull()).isTrue();
        assertThat(open.path("version").asLong()).isEqualTo(contract.path("version").asLong() + 2);
        assertThat(request(HttpMethod.POST, contractPath + "/close", buyer, closeAction(open.path("version").asLong(), "停止交付"), 409)
                .path("receiptStatus").asText()).isEqualTo("PENDING_CORRECTION");
        var corrected = receiptReturnInput(contract, "CORRECT", "35", "35", "0", null,
                List.of(allocation(leftLine, "21"), allocation(rightLine, "14")), original + 1);
        request(HttpMethod.PUT, path, receiver, corrected, 403);
        request(HttpMethod.POST, path + "/submit", receiver, receiptAction(original + 1), 403);
        var newSlip = new java.util.HashMap<>(corrected);
        newSlip.put("deliveryNo", "OTHER-SLIP");
        assertThat(request(HttpMethod.PUT, path, buyer, newSlip, 400).path("fields").has("deliveryNo")).isTrue();
        var invalid = receiptReturnInput(contract, "CORRECT", "35", "35", "0", null,
                List.of(allocation(leftLine, "20"), allocation(rightLine, "14")), original + 1);
        var incomplete = request(HttpMethod.PUT, path, buyer, invalid, 200);
        request(HttpMethod.POST, path + "/submit", buyer, receiptAction(incomplete.path("version").asLong()), 400);
        assertThat(request(HttpMethod.GET, contractPath, buyer, null, 200).at("/receiptProgress/0/acceptedQuantity").asText()).isEqualTo("0.000");
        var finalInput = new java.util.HashMap<>(corrected);
        finalInput.put("version", incomplete.path("version").asLong());
        var saved = request(HttpMethod.PUT, path, buyer, finalInput, 200);
        var resubmit = receiptAction(saved.path("version").asLong());
        var complete = request(HttpMethod.POST, path + "/submit", buyer, resubmit, 200);
        assertThat(complete.path("receiptId").asText()).isEqualTo(posted.path("receiptId").asText());
        assertThat(complete.path("status").asText()).isEqualTo("POSTED");
        assertThat(complete.at("/history/0/snapshot/lines/0/acceptedQuantity").asText()).isEqualTo("53.000");
        assertThat(complete.at("/history/2/snapshot/lines/0/acceptedQuantity").asText()).isEqualTo("35.000");
        assertThat(request(HttpMethod.POST, path + "/submit", buyer, resubmit, 200)).isEqualTo(complete);
        assertThat(request(HttpMethod.POST, path + "/reverse", buyer, attempt, 200)).isEqualTo(reversed);
        var progress = request(HttpMethod.GET, contractPath, buyer, null, 200);
        assertThat(progress.at("/receiptProgress/0/acceptedQuantity").asText()).isEqualTo("35.000");
        assertThat(readContractPlan(buyer, left).at("/lineCommitments/0/acceptedQuantity").asText()).isEqualTo("21.000");
        assertThat(readContractPlan(buyer, right).at("/lineCommitments/0/acceptedQuantity").asText()).isEqualTo("14.000");
        request(HttpMethod.POST, contractPath + "/close", buyer, closeAction(progress.path("version").asLong(), "余量不再交付"), 200);
        assertThat(request(HttpMethod.POST, path + "/reverse", buyer, closeAction(complete.path("version").asLong(), "已结束后撤销"), 409)
                .path("code").asText()).isEqualTo("PURCHASE_CONTRACT_STATE_CONFLICT");
    }

    @Test
    void correctedOverageCanBeRejectedAndResubmittedWithoutRestoringTheOldPosting() {
        var buyer = login("buyer");
        var receiver = login("receiver");
        var plan = approvedContractPlan(buyer, login("reviewer"), "100");
        String line = plan.at("/lines/0/planLineId").asText();
        var contract = activateContract(buyer, contractDraft(buyer, contractSupplier(buyer), "100", List.of(allocation(line, "100"))), 200);
        String contractPath = "/purchase/contracts/" + contract.path("contractId").asText();
        var first = submitReceiptDraft(contractPath, receiver, receiptInput(contract, "CHANGE", "53", "53", "0", List.of(allocation(line, "53"))));
        String path = "/purchase/receipts/" + first.path("receiptId").asText();
        var reversed = request(HttpMethod.POST, path + "/reverse", buyer, closeAction(first.path("version").asLong(), "重新核对"), 200);
        submitReceiptDraft(contractPath, receiver, receiptInput(contract, "OTHER", "10", "10", "0", List.of(allocation(line, "10"))));
        var saved = request(HttpMethod.PUT, path, buyer,
                receiptReturnInput(contract, "CHANGE", "95", "95", "0", null, List.of(allocation(line, "95")), reversed.path("version").asLong()), 200);
        var pending = request(HttpMethod.POST, path + "/submit", buyer, receiptAction(saved.path("version").asLong()), 200);
        assertThat(pending.path("status").asText()).isEqualTo("PENDING_REVIEW");
        assertThat(pending.at("/pendingReview/overages/0/projectedQuantity").asText()).isEqualTo("105.000");
        assertThat(request(HttpMethod.GET, contractPath, buyer, null, 200).at("/receiptProgress/0/acceptedQuantity").asText()).isEqualTo("10.000");
        var rejected = request(HttpMethod.POST, path + "/review", buyer, receiptReview(pending, "REJECT", "超出剩余可收量"), 200);
        assertThat(rejected.path("status").asText()).isEqualTo("PENDING_CORRECTION");
        assertThat(readContractPlan(buyer, plan).at("/lineCommitments/0/acceptedQuantity").asText()).isEqualTo("10.000");
        var fixed = receiptReturnInput(contract, "CHANGE", "95", "90", "5", "退回多发的 5 吨",
                List.of(allocation(line, "90")), rejected.path("version").asLong());
        request(HttpMethod.PUT, path, receiver, fixed, 403);
        var ready = request(HttpMethod.PUT, path, buyer, fixed, 200);
        var complete = request(HttpMethod.POST, path + "/submit", buyer, receiptAction(ready.path("version").asLong()), 200);
        assertThat(complete.path("status").asText()).isEqualTo("POSTED");
        assertThat(complete.at("/history/3/snapshot/review/reason").asText()).isEqualTo("超出剩余可收量");
        assertThat(readContractPlan(buyer, plan).at("/lineCommitments/0/acceptedQuantity").asText()).isEqualTo("100.000");
    }

    @Test
    void concurrentReversalsOnlySubtractOnceAndFailureToSaveHistoryRollsBack() throws Exception {
        var buyer = login("buyer");
        var receiver = login("receiver");
        var plan = approvedContractPlan(buyer, login("reviewer"), "20");
        String line = plan.at("/lines/0/planLineId").asText();
        var contract = activateContract(buyer, contractDraft(buyer, contractSupplier(buyer), "20", List.of(allocation(line, "20"))), 200);
        String contractPath = "/purchase/contracts/" + contract.path("contractId").asText();
        var posted = submitReceiptDraft(contractPath, receiver, receiptInput(contract, "REVERSE", "15", "15", "0", List.of(allocation(line, "15"))));
        String id = posted.path("receiptId").asText();
        String path = "/purchase/receipts/" + id;
        long version = posted.path("version").asLong();
        long contractVersion = request(HttpMethod.GET, contractPath, buyer, null, 200).path("version").asLong();
        jdbc.sql("""
                INSERT INTO purchase_receipt_action(receipt_id, action, actor_id, request_id, requested_version,
                    result_version, occurred_at, snapshot)
                VALUES (?, 'TEST', ?, ?, ?, ?, UTC_TIMESTAMP(6), '{}')
                """).params(id, UUID.randomUUID().toString(), UUID.randomUUID().toString(), version, version + 1).update();
        try {
            request(HttpMethod.POST, path + "/reverse", buyer, closeAction(version, "模拟历史写入失败"), 500);
            assertThat(request(HttpMethod.GET, path, buyer, null, 200)).isEqualTo(posted);
            var progress = request(HttpMethod.GET, contractPath, buyer, null, 200);
            assertThat(progress.path("version").asLong()).isEqualTo(contractVersion);
            assertThat(progress.at("/receiptProgress/0/acceptedQuantity").asText()).isEqualTo("15.000");
            assertThat(readContractPlan(buyer, plan).at("/lineCommitments/0/acceptedQuantity").asText()).isEqualTo("15.000");
        } finally {
            jdbc.sql("DELETE FROM purchase_receipt_action WHERE receipt_id = ? AND action = 'TEST'").param(id).update();
        }
        var pool = Executors.newFixedThreadPool(2);
        try (var other = secondServer()) {
            var gate = new CyclicBarrier(2);
            var roots = List.of(client.getRootUri(), "http://127.0.0.1:" + other.getWebServer().getPort());
            var jobs = roots.stream().map(root -> pool.submit(() -> {
                var headers = new HttpHeaders();
                headers.setBearerAuth(buyer);
                gate.await(10, TimeUnit.SECONDS);
                return client.exchange(root + "/api/v1" + path + "/reverse", HttpMethod.POST,
                        new HttpEntity<>(closeAction(version, "并发请求"), headers), JsonNode.class).getStatusCode().value();
            })).toList();
            assertThat(List.of(jobs.get(0).get(30, TimeUnit.SECONDS), jobs.get(1).get(30, TimeUnit.SECONDS))).containsExactlyInAnyOrder(200, 409);
        } finally {
            pool.shutdownNow();
        }
        var reversed = request(HttpMethod.GET, path, buyer, null, 200);
        assertThat(reversed.path("history").size()).isEqualTo(2);
        assertThat(reversed.path("status").asText()).isEqualTo("PENDING_CORRECTION");
        assertThat(reversed.at("/lastReversal/contractVersion").asLong()).isEqualTo(contractVersion + 1);
        assertThat(readContractPlan(buyer, plan).at("/lineCommitments/0/acceptedQuantity").asText()).isEqualTo("0.000");
    }

    @Test
    void contractClosureAndReversalCannotBothCommitFromTheSameState() throws Exception {
        var buyer = login("buyer");
        var receiver = login("receiver");
        var plan = approvedContractPlan(buyer, login("reviewer"), "20");
        String line = plan.at("/lines/0/planLineId").asText();
        var contract = activateContract(buyer, contractDraft(buyer, contractSupplier(buyer), "20", List.of(allocation(line, "20"))), 200);
        String contractPath = "/purchase/contracts/" + contract.path("contractId").asText();
        var posted = submitReceiptDraft(contractPath, receiver, receiptInput(contract, "BATCH", "20", "20", "0", List.of(allocation(line, "20"))));
        String batchPath = "/purchase/receipts/" + posted.path("receiptId").asText();
        long version = request(HttpMethod.GET, contractPath, buyer, null, 200).path("version").asLong();
        var pool = Executors.newFixedThreadPool(2);
        try (var other = secondServer()) {
            var gate = new CyclicBarrier(2);
            var headers = new HttpHeaders();
            headers.setBearerAuth(buyer);
            var close = pool.submit(() -> {
                gate.await(10, TimeUnit.SECONDS);
                return client.exchange(client.getRootUri() + "/api/v1" + contractPath + "/close", HttpMethod.POST,
                        new HttpEntity<>(closeAction(version, null), headers), JsonNode.class).getStatusCode().value();
            });
            var reverse = pool.submit(() -> {
                gate.await(10, TimeUnit.SECONDS);
                return client.exchange("http://127.0.0.1:" + other.getWebServer().getPort() + "/api/v1" + batchPath + "/reverse",
                        HttpMethod.POST, new HttpEntity<>(closeAction(posted.path("version").asLong(), "核对原磅单"), headers),
                        JsonNode.class).getStatusCode().value();
            });
            int closing = close.get(30, TimeUnit.SECONDS);
            assertThat(List.of(closing, reverse.get(30, TimeUnit.SECONDS))).containsExactlyInAnyOrder(200, 409);
            var result = request(HttpMethod.GET, contractPath, buyer, null, 200);
            if (closing == 200) {
                assertThat(result.path("status").asText()).isEqualTo("CLOSED");
                assertThat(result.at("/receiptProgress/0/acceptedQuantity").asText()).isEqualTo("20.000");
            } else {
                assertThat(result.path("status").asText()).isEqualTo("ACTIVE");
                assertThat(result.at("/receiptProgress/0/acceptedQuantity").asText()).isEqualTo("0.000");
                assertThat(request(HttpMethod.POST, contractPath + "/close", buyer,
                        closeAction(result.path("version").asLong(), "停止到货"), 409)
                        .path("receiptStatus").asText()).isEqualTo("PENDING_CORRECTION");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void receiptListReportsBatchQuantitiesSeparatelyForEachUnit() {
        var buyer = login("buyer");
        var reviewer = login("reviewer");
        var receiver = login("receiver");
        var planInput = purchasePlan("混合单位收货验收", "25");
        planInput.put("lines", List.of(
                Map.of("materialCode", "COIL-01", "materialName", "钢卷", "unit", "T", "quantity", "25"),
                Map.of("materialCode", "PART-01", "materialName", "隔板", "unit", "件", "quantity", "5")));
        var draftPlan = request(HttpMethod.POST, "/purchase/plans", buyer, planInput, 201);
        var planPath = "/purchase/plans/" + draftPlan.path("planId").asText();
        request(HttpMethod.POST, planPath + "/submit", buyer, receiptAction(1), 200);
        var plan = request(HttpMethod.POST, planPath + "/review", reviewer,
                Map.of("version", 2, "requestId", UUID.randomUUID(), "decision", "APPROVE"), 200);
        String steel = plan.at("/lines/0/planLineId").asText();
        String parts = plan.at("/lines/1/planLineId").asText();
        var input = contractInput(contractSupplier(buyer), "25", List.of(allocation(steel, "25")));
        input.put("lines", List.of(Map.of("quantity", "25", "allocations", List.of(allocation(steel, "25"))),
                Map.of("quantity", "5", "allocations", List.of(allocation(parts, "5")))));
        var contract = activateContract(buyer, request(HttpMethod.POST, "/purchase/contracts", buyer, input, 201), 200);
        String contractId = contract.path("contractId").asText();
        var accepted = submitReceiptDraft("/purchase/contracts/" + contractId, receiver,
                Map.of("deliveryNo", "MIXED-UNITS", "arrivedAt", "2027-01-18T14:05:00+08:00", "lines", List.of(
                        Map.of("contractLineId", contract.at("/lines/0/contractLineId").asText(),
                                "weighedQuantity", "10.125", "acceptedQuantity", "10", "returnedQuantity", "0.125",
                                "acceptedCoilCount", 2, "returnReason", "差额退回", "allocations", List.of(allocation(steel, "10"))),
                        Map.of("contractLineId", contract.at("/lines/1/contractLineId").asText(),
                                "weighedQuantity", "2", "acceptedQuantity", "2", "returnedQuantity", "0",
                                "allocations", List.of(allocation(parts, "2"))))));
        assertThat(accepted.path("status").asText()).isEqualTo("POSTED");
        var quantities = request(HttpMethod.GET, "/purchase/receipts?contractId=" + contractId, reviewer, null, 200)
                .at("/items/0/quantities");
        assertThat(quantities.size()).isEqualTo(2);
        assertThat(quantities.at("/0/unit").asText()).isEqualTo("T");
        assertThat(quantities.at("/0/weighedQuantity").asText()).isEqualTo("10.125");
        assertThat(quantities.at("/0/returnedQuantity").asText()).isEqualTo("0.125");
        assertThat(quantities.at("/1/unit").asText()).isEqualTo("件");
        assertThat(quantities.at("/1/acceptedQuantity").asText()).isEqualTo("2.000");
        assertThat(quantities.at("/1/acceptedCoilCount").isNull()).isTrue();
    }

    @Test
    void warehousePostsAcceptedReceiptInTwoBinsAndKeepsThePurchaseTotal() {
        var buyer = login("buyer");
        var keeper = login("admin");
        var plan = approvedContractPlan(buyer, login("reviewer"), "40");
        var contract = activateContract(buyer, contractDraft(buyer, contractSupplier(buyer), "40",
                List.of(allocation(plan.at("/lines/0/planLineId").asText(), "40"))), 200);
        String contractPath = "/purchase/contracts/" + contract.path("contractId").asText();
        String deliveryNo = "WH-" + UUID.randomUUID();
        var receipt = submitReceiptDraft(contractPath, login("receiver"), receiptInput(contract, deliveryNo,
                "35", "35", "0", List.of(allocation(plan.at("/lines/0/planLineId").asText(), "35"))));
        var firstBin = warehouseLocation(keeper, "A01");
        var secondBin = warehouseLocation(keeper, "A02");
        var first = request(HttpMethod.POST, "/warehouse/inbounds", keeper, inboundDraft(receipt, firstBin, "20"), 201);
        String receiptId = receipt.path("receiptId").asText();
        assertThat(request(HttpMethod.GET, "/warehouse/pending-receipts/" + receiptId, keeper, null, 200)
                .at("/lines/0/remainingQuantity").asText()).isEqualTo("35.000");
        request(HttpMethod.POST, "/warehouse/inbounds/" + first.at("/inbound/inboundId").asText() + "/confirm", keeper,
                receiptAction(1), 200);
        var updatedContract = request(HttpMethod.GET, contractPath, buyer, null, 200);
        request(HttpMethod.POST, contractPath + "/close", buyer,
                closeAction(updatedContract.path("version").asLong(), "剩余 5 吨停止交付"), 200);
        assertThat(request(HttpMethod.GET, "/warehouse/pending-receipts/" + receiptId, keeper, null, 200)
                .at("/lines/0/remainingQuantity").asText()).isEqualTo("15.000");
        var second = request(HttpMethod.POST, "/warehouse/inbounds", keeper, inboundDraft(receipt, secondBin, "15"), 201);
        request(HttpMethod.POST, "/warehouse/inbounds/" + second.at("/inbound/inboundId").asText() + "/confirm", keeper,
                receiptAction(1), 200);

        var summary = request(HttpMethod.GET, "/warehouse/stocks/summary?deliveryNo=" + deliveryNo, keeper, null, 200);
        assertThat(summary.at("/items/0/onHandQuantity").asText()).isEqualTo("35.000");
        var details = request(HttpMethod.GET, "/warehouse/stocks/details?deliveryNo=" + deliveryNo, keeper, null, 200);
        assertThat(details.path("items").size()).isEqualTo(2);
        assertThat(details.at("/items/0/batchId")).isEqualTo(details.at("/items/1/batchId"));
        var source = request(HttpMethod.GET, "/warehouse/receipts/" + receiptId, keeper, null, 200);
        assertThat(source.at("/receipt/deliveryNo").asText()).isEqualTo(deliveryNo);
        assertThat(source.at("/lines/0/specification/materialName").asText()).isEqualTo("冷轧卷");
        assertThat(source.at("/lines/0/weighedQuantity").asText()).isEqualTo("35.000");
        var trace = request(HttpMethod.GET, "/warehouse/receipts/" + receiptId + "/inbounds", buyer, null, 200);
        assertThat(trace.path("items").size()).isEqualTo(2);
        assertThat(trace.at("/items/0/movements/0/deliveryNo").asText()).isEqualTo(deliveryNo);
        assertThat(request(HttpMethod.GET, contractPath, buyer, null, 200).at("/receiptProgress/0/acceptedQuantity").asText())
                .isEqualTo("35.000");
    }

    @Test
    void warehouseReversesAnIncorrectInboundAndRepostsAgainstTheSameFormalReceipt() {
        var buyer = login("buyer");
        var keeper = login("keeper");
        var plan = approvedContractPlan(buyer, login("reviewer"), "35");
        var allocations = List.of(allocation(plan.at("/lines/0/planLineId").asText(), "35"));
        var contract = activateContract(buyer, contractDraft(buyer, contractSupplier(buyer), "35", allocations), 200);
        String contractPath = "/purchase/contracts/" + contract.path("contractId").asText();
        var receipt = submitReceiptDraft(contractPath, login("receiver"), receiptInput(contract, "WH-REVERSE-" + UUID.randomUUID(),
                "35", "35", "0", allocations));
        var bin = warehouseLocation(keeper, "REV");
        String original = warehouseInboundPath(keeper, receipt, bin, "22");
        var confirmed = request(HttpMethod.POST, original + "/confirm", keeper, receiptAction(1), 200);
        var command = closeAction(2, "入库重量录错");
        request(HttpMethod.POST, original + "/reverse", buyer, command, 403);
        var reversed = request(HttpMethod.POST, original + "/reverse", keeper, command, 200);
        assertThat(reversed.at("/inbound/status").asText()).isEqualTo("REVERSED");
        assertThat(reversed.at("/reversal/reason").asText()).isEqualTo("入库重量录错");
        assertThat(reversed.at("/lines/0/quantity").asText()).isEqualTo("22.000");
        assertThat(reversed.at("/receiptLines/0/remainingQuantity").asText()).isEqualTo("35.000");
        assertThat(reversed.at("/movements/0/movementId")).isEqualTo(confirmed.at("/movements/0/movementId"));
        assertThat(reversed.at("/movements/1/batchId")).isEqualTo(confirmed.at("/movements/0/batchId"));
        assertThat(reversed.at("/movements/1/locationId")).isEqualTo(confirmed.at("/movements/0/locationId"));
        assertThat(reversed.at("/movements/1/quantity").asText()).isEqualTo("-22.000");
        assertThat(reversed.at("/movements/1/balanceAfter").asText()).isEqualTo("0.000");
        assertThat(request(HttpMethod.POST, original + "/reverse", keeper, command, 200)).isEqualTo(reversed);

        String replacement = warehouseInboundPath(keeper, receipt, bin, "20");
        var reposted = request(HttpMethod.POST, replacement + "/confirm", keeper, receiptAction(1), 200);
        assertThat(reposted.at("/inbound/sourceVersion")).isEqualTo(reversed.at("/inbound/sourceVersion"));
        assertThat(reposted.at("/receiptLines/0/remainingQuantity").asText()).isEqualTo("15.000");
        var trace = request(HttpMethod.GET, "/warehouse/receipts/" + receipt.path("receiptId").asText() + "/inbounds", buyer, null, 200);
        assertThat(trace.path("items").findValuesAsText("status")).containsExactlyInAnyOrder("REVERSED", "CONFIRMED");
        assertThat(request(HttpMethod.GET, contractPath, buyer, null, 200).at("/receiptProgress/0/acceptedQuantity").asText())
                .isEqualTo("35.000");
        assertThat(readContractPlan(buyer, plan).at("/lineCommitments/0/acceptedQuantity").asText()).isEqualTo("35.000");
    }

    @Test
    void warehouseInboundReversalRollsBackWhenAnOriginalRowIsBlocked() {
        var keeper = login("keeper");
        var receipt = warehouseCountReceipt("35");
        var firstBin = warehouseLocation(keeper, "REV-A01");
        var secondBin = warehouseLocation(keeper, "REV-A02");
        var buffer = warehouseLocation(keeper, "REV-BUFFER");
        String contractLine = receipt.at("/lines/0/contractLineId").asText();
        String secondBinId = secondBin.path("locationId").asText();
        var draft = inboundDraft(receipt, firstBin, "10");
        draft.put("lines", List.of(Map.of("contractLineId", contractLine, "locationId", firstBin.path("locationId").asText(), "quantity", "10"),
                Map.of("contractLineId", contractLine, "locationId", secondBinId, "quantity", "12")));
        var saved = request(HttpMethod.POST, "/warehouse/inbounds", keeper, draft, 201);
        String id = saved.at("/inbound/inboundId").asText();
        String path = "/warehouse/inbounds/" + id;
        var confirmed = request(HttpMethod.POST, path + "/confirm", keeper, receiptAction(1), 200);
        String batch = confirmed.at("/movements/0/batchId").asText();
        request(HttpMethod.POST, path + "/reverse", keeper, closeAction(2, " "), 400);
        var command = closeAction(2, "按实际库位重做");
        var count = request(HttpMethod.POST, "/warehouse/counts", keeper, Map.of("locationId", secondBinId, "requestId", UUID.randomUUID()), 201);
        var frozen = request(HttpMethod.POST, path + "/reverse", keeper, command, 409);
        assertThat(frozen.path("code").asText()).isEqualTo("LOCATION_FROZEN");
        assertThat(frozen.path("locationId").asText()).isEqualTo(secondBinId);
        assertThat(frozen.path("batchId").asText()).isEqualTo(batch);
        assertThat(request(HttpMethod.GET, path, keeper, null, 200)).isEqualTo(confirmed);
        request(HttpMethod.POST, "/warehouse/counts/" + count.at("/count/countId").asText() + "/cancel",
                keeper, closeAction(1, "解冻继续验收"), 200);

        var otherReceipt = warehouseCountReceipt("8");
        request(HttpMethod.POST, warehouseInboundPath(keeper, otherReceipt, secondBin, "8") + "/confirm", keeper, receiptAction(1), 200);
        request(HttpMethod.POST, "/warehouse/transfers", keeper, warehouseTransferInput(batch, secondBin, buffer, "5"), 201);
        var shortage = request(HttpMethod.POST, path + "/reverse", keeper, command, 409);
        assertThat(shortage.path("code").asText()).isEqualTo("INBOUND_REVERSAL_INSUFFICIENT_STOCK");
        assertThat(shortage.path("shortageQuantity").asText()).isEqualTo("5.000");
        assertThat(request(HttpMethod.GET, path, keeper, null, 200)).isEqualTo(confirmed);
        request(HttpMethod.POST, "/warehouse/transfers", keeper, warehouseTransferInput(batch, buffer, secondBin, "5"), 201);
        request(HttpMethod.POST, warehouseInboundPath(keeper, receipt, secondBin, "3") + "/confirm", keeper, receiptAction(1), 200);
        String requester = login("press1");
        var material = request(HttpMethod.POST, "/warehouse/material-requests", requester, materialRequestInput("冲压车间", batch, "2"), 201);
        String materialPath = "/warehouse/material-requests/" + material.at("/request/materialRequestId").asText();
        var issued = request(HttpMethod.POST, materialPath + "/issues", keeper, Map.of("version", 1, "requestId", UUID.randomUUID(),
                "allocations", List.of(Map.of("requestLineId", material.at("/lines/0/requestLineId").asText(), "batchId", batch,
                        "locationId", secondBinId, "quantity", "2"))), 201);
        var unreturned = request(HttpMethod.POST, path + "/reverse", keeper, command, 409);
        assertThat(unreturned.path("code").asText()).isEqualTo("INBOUND_HAS_UNRETURNED_MATERIAL");
        assertThat(unreturned.path("unreturnedQuantity").asText()).isEqualTo("2.000");
        assertThat(unreturned.path("shortageQuantity").asText()).isEqualTo("0.000");
        assertThat(request(HttpMethod.GET, "/warehouse/stock-movements?sourceId=" + id + "&sourceType=INBOUND_REVERSAL",
                keeper, null, 200).path("total").asInt()).isZero();

        request(HttpMethod.POST, "/warehouse/issues/" + issued.at("/issues/0/issueId").asText() + "/returns", keeper,
                Map.of("version", 2, "requestId", UUID.randomUUID(), "reason", "实物已退回", "lines", List.of(
                        Map.of("issueAllocationId", issued.at("/issues/0/allocations/0/allocationId").asText(), "quantity", "2"))), 201);
        var reversed = request(HttpMethod.POST, path + "/reverse", keeper, command, 200);
        assertThat(reversed.at("/receiptLines/0/remainingQuantity").asText()).isEqualTo("32.000");
        var movements = request(HttpMethod.GET, "/warehouse/stock-movements?sourceType=INBOUND_REVERSAL&sourceId=" + id, keeper, null, 200)
                .path("items");
        assertThat(movements.findValuesAsText("quantity")).containsExactlyInAnyOrder("-10.000", "-12.000");
        assertThat(movements.findValuesAsText("balanceAfter")).containsExactlyInAnyOrder("0.000", "3.000");
    }

    @Test
    void warehouseInboundReversalCanOnlyPostOnceAcrossTwoAccounts() throws Exception {
        var actors = List.of(login("keeper"), login("admin"));
        var receipt = warehouseCountReceipt("35");
        var bin = warehouseLocation(actors.get(0), "REVERSE-RACE");
        String path = warehouseInboundPath(actors.get(0), receipt, bin, "22");
        var confirmed = request(HttpMethod.POST, path + "/confirm", actors.get(0), receiptAction(1), 200);
        var commands = List.of(closeAction(2, "过磅正确，入库单录错"), closeAction(2, "仓库重复办理冲销"));
        var start = new CyclicBarrier(2);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var first = workers.submit(() -> postTogether("/api/v1" + path + "/reverse", actors.get(0), commands.get(0), start));
            var second = workers.submit(() -> postTogether("/api/v1" + path + "/reverse", actors.get(1), commands.get(1), start));
            var results = List.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS));
            assertThat(results.stream().map(result -> result.getStatusCode().value()).toList()).containsExactlyInAnyOrder(200, 409);
            int winner = results.get(0).getStatusCode().value() == 200 ? 0 : 1;
            var reversed = results.get(winner).getBody();
            assertThat(results.get(1 - winner).getBody().path("code").asText()).isEqualTo("INBOUND_NOT_REVERSIBLE");
            assertThat(request(HttpMethod.POST, path + "/reverse", actors.get(winner), commands.get(winner), 200)).isEqualTo(reversed);
            var changed = new java.util.HashMap<>(commands.get(winner));
            changed.put("reason", "理由发生变化");
            assertThat(request(HttpMethod.POST, path + "/reverse", actors.get(winner), changed, 409).path("code").asText())
                    .isEqualTo("REQUEST_ID_CONFLICT");
            String id = confirmed.at("/inbound/inboundId").asText();
            var ledger = request(HttpMethod.GET, "/warehouse/stock-movements?sourceType=INBOUND_REVERSAL&sourceId=" + id,
                    actors.get(0), null, 200);
            assertThat(ledger.path("total").asInt()).isOne();
            assertThat(ledger.at("/items/0/balanceAfter").asText()).isEqualTo("0.000");
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void warehouseLetsOnlyOneOfTwoDraftsOverlappingTheSameReceiptPost() throws Exception {
        var buyer = login("buyer");
        var keeper = login("keeper");
        var admin = login("admin");
        var plan = approvedContractPlan(buyer, login("reviewer"), "40");
        var contract = activateContract(buyer, contractDraft(buyer, contractSupplier(buyer), "40",
                List.of(allocation(plan.at("/lines/0/planLineId").asText(), "40"))), 200);
        String contractPath = "/purchase/contracts/" + contract.path("contractId").asText();
        String deliveryNo = "WH-RACE-" + UUID.randomUUID();
        var receipt = submitReceiptDraft(contractPath, login("receiver"), receiptInput(contract, deliveryNo,
                "35", "35", "0", List.of(allocation(plan.at("/lines/0/planLineId").asText(), "35"))));
        var bin = warehouseLocation(keeper, "RACE");
        var draft1 = request(HttpMethod.POST, "/warehouse/inbounds", keeper, inboundDraft(receipt, bin, "20"), 201);
        var draft2 = request(HttpMethod.POST, "/warehouse/inbounds", admin, inboundDraft(receipt, bin, "20"), 201);
        var paths = List.of("/warehouse/inbounds/" + draft1.at("/inbound/inboundId").asText(),
                "/warehouse/inbounds/" + draft2.at("/inbound/inboundId").asText());
        var actors = List.of(keeper, admin);
        var commands = List.of(receiptAction(1), receiptAction(1));
        var start = new CyclicBarrier(2);
        var workers = Executors.newFixedThreadPool(2);
        List<ResponseEntity<JsonNode>> results;
        try {
            var requests = java.util.stream.IntStream.range(0, 2).mapToObj(index -> workers.submit(() ->
                    postTogether("/api/v1" + paths.get(index) + "/confirm", actors.get(index), commands.get(index), start))).toList();
            results = List.of(requests.get(0).get(15, TimeUnit.SECONDS), requests.get(1).get(15, TimeUnit.SECONDS));
        } finally {
            workers.shutdownNow();
        }
        assertThat(results.stream().map(result -> result.getStatusCode().value()).toList()).containsExactlyInAnyOrder(200, 409);
        int winner = results.get(0).getStatusCode().value() == 200 ? 0 : 1;
        int loser = 1 - winner;
        assertThat(results.get(loser).getBody().path("remainingQuantity").asText()).isEqualTo("15.000");
        var update = inboundDraft(receipt, bin, "15");
        update.put("version", 1);
        request(HttpMethod.PUT, paths.get(loser), actors.get(loser), update, 200);
        request(HttpMethod.POST, paths.get(loser) + "/confirm", actors.get(loser), receiptAction(2), 200);
        assertThat(request(HttpMethod.POST, paths.get(winner) + "/confirm", actors.get(winner), commands.get(winner), 200))
                .isEqualTo(results.get(winner).getBody());
        var summary = request(HttpMethod.GET, "/warehouse/stocks/summary?deliveryNo=" + deliveryNo, keeper, null, 200);
        assertThat(summary.at("/items/0/onHandQuantity").asText()).isEqualTo("35.000");
        var reversal = new java.util.HashMap<>(receiptAction(receipt.path("version").asLong()));
        reversal.put("reason", "先处理仓库库存");
        assertThat(request(HttpMethod.POST, "/purchase/receipts/" + receipt.path("receiptId").asText() + "/reverse", buyer, reversal, 409)
                .path("code").asText()).isEqualTo("RECEIPT_HAS_WAREHOUSE_INBOUND");
    }

    @Test
    void receiptCorrectionPreparationPausesWarehouseUntilCancelled() {
        var buyer = login("buyer");
        var keeper = login("keeper");
        var receipt = warehouseCountReceipt("35");
        String id = receipt.path("receiptId").asText();
        long version = receipt.path("version").asLong();
        String purchase = "/purchase/receipts/" + id;
        String preparation = purchase + "/correction-preparation";
        var bin = warehouseLocation(keeper, "PREP");
        var posted = request(HttpMethod.POST, warehouseInboundPath(keeper, receipt, bin, "20") + "/confirm",
                keeper, receiptAction(1), 200);
        String batch = posted.at("/movements/0/batchId").asText();
        var draft = warehouseInboundPath(keeper, receipt, bin, "10");
        var start = closeAction(version, "核对原磅单");
        request(HttpMethod.POST, preparation, login("receiver"), start, 403);
        var prepared = request(HttpMethod.POST, preparation, buyer, start, 201);
        assertThat(prepared.at("/preparation/status").asText()).isEqualTo("ACTIVE");
        assertThat(prepared.at("/preparation/sourceVersion").asLong()).isEqualTo(version);
        assertThat(prepared.path("confirmedInbounds").asInt()).isOne();
        assertThat(request(HttpMethod.POST, preparation, buyer, start, 201)).isEqualTo(prepared);
        assertThat(request(HttpMethod.GET, "/warehouse/stocks/details?batchId=" + batch, keeper, null, 200)
                .at("/items/0/availableQuantity").asText()).isEqualTo("0.000");
        assertThat(request(HttpMethod.POST, draft + "/confirm", keeper, receiptAction(1), 409)
                .path("code").asText()).isEqualTo("RECEIPT_CORRECTION_PREPARATION");
        var purchaseDetail = request(HttpMethod.GET, purchase, buyer, null, 200);
        assertThat(purchaseDetail.path("version").asLong()).isEqualTo(version);
        assertThat(purchaseDetail.at("/lines/0/acceptedQuantity").asText()).isEqualTo("35.000");
        var firstPreparation = prepared.at("/preparation/preparationId").asText();
        var cancelFirst = closeAction(version, "核对后无需改磅单");
        cancelFirst.put("preparationId", firstPreparation);
        var cancelled = request(HttpMethod.POST, preparation + "/cancel", buyer, cancelFirst, 200);
        var restarted = request(HttpMethod.POST, preparation, buyer, closeAction(version, "重新核对原磅单"), 201);
        assertThat(request(HttpMethod.POST, preparation + "/cancel", buyer, cancelFirst, 200)).isEqualTo(cancelled);
        var staleCancellation = closeAction(version, "页面未刷新");
        staleCancellation.put("preparationId", firstPreparation);
        assertThat(request(HttpMethod.POST, preparation + "/cancel", buyer, staleCancellation, 409)
                .path("code").asText()).isEqualTo("CORRECTION_PREPARATION_CHANGED");
        assertThat(request(HttpMethod.GET, preparation, buyer, null, 200).at("/preparation/preparationId"))
                .isEqualTo(restarted.at("/preparation/preparationId"));
        request(HttpMethod.POST, preparation + "/cancel", buyer, closeAction(version, "二次核对完成"), 200);
        assertThat(request(HttpMethod.POST, draft + "/confirm", keeper, receiptAction(1), 200)
                .at("/receiptLines/0/remainingQuantity").asText()).isEqualTo("5.000");
    }

    @Test
    void receiptCorrectionClearsTheOriginalWarehouseVersionBeforeReposting() {
        var buyer = login("buyer");
        var keeper = login("keeper");
        var press = login("press1");
        var receipt = warehouseCountReceipt("35");
        String id = receipt.path("receiptId").asText();
        long version = receipt.path("version").asLong();
        String purchase = "/purchase/receipts/" + id;
        String preparation = purchase + "/correction-preparation";
        String contractPath = "/purchase/contracts/" + receipt.path("contractId").asText();
        var origin = warehouseLocation(keeper, "OLD");
        var buffer = warehouseLocation(keeper, "BUFFER");
        String originId = origin.path("locationId").asText();
        String inbound = warehouseInboundPath(keeper, receipt, origin, "20");
        var original = request(HttpMethod.POST, inbound + "/confirm", keeper, receiptAction(1), 200);
        String batch = original.at("/movements/0/batchId").asText();
        var draft = warehouseInboundPath(keeper, receipt, origin, "10");
        var want = request(HttpMethod.POST, "/warehouse/material-requests", press, materialRequestInput("冲压车间", batch, "5"), 201);
        String requestPath = "/warehouse/material-requests/" + want.at("/request/materialRequestId").asText();
        String requestLine = want.at("/lines/0/requestLineId").asText();
        var issued = request(HttpMethod.POST, requestPath + "/issues", keeper, preparationIssue(1, requestLine, batch, originId, "4"), 201);
        request(HttpMethod.POST, "/warehouse/transfers", keeper, warehouseTransferInput(batch, origin, buffer, "3"), 201);
        var prepared = request(HttpMethod.POST, preparation, buyer, closeAction(version, "核对实收"), 201);
        assertThat(prepared.at("/blockedLines/0/unreturnedQuantity").asText()).isEqualTo("4.000");
        assertThat(prepared.at("/blockedLines/0/shortageQuantity").asText()).isEqualTo("7.000");
        assertThat(request(HttpMethod.GET, "/warehouse/pending-receipts/" + id, keeper, null, 200)
                .path("correctionPreparation").asBoolean()).isTrue();
        var count = request(HttpMethod.POST, "/warehouse/counts", keeper, Map.of("locationId", originId, "requestId", UUID.randomUUID()), 201);
        var frozenSummary = request(HttpMethod.GET, "/warehouse/stocks/summary?deliveryNo=" + receipt.path("deliveryNo").asText(), keeper, null, 200);
        assertThat(frozenSummary.at("/items/0/onHandQuantity").asText()).isEqualTo("16.000");
        assertThat(frozenSummary.at("/items/0/availableQuantity").asText()).isEqualTo("0.000");
        request(HttpMethod.POST, "/warehouse/counts/" + count.at("/count/countId").asText() + "/cancel", keeper,
                closeAction(1, "盘点结束"), 200);
        assertThat(request(HttpMethod.POST, requestPath + "/issues", keeper, preparationIssue(2, requestLine, batch, originId, "1"), 409)
                .path("code").asText()).isEqualTo("RECEIPT_CORRECTION_PREPARATION");
        assertThat(request(HttpMethod.GET, requestPath + "/issue-stock?requestLineId=" + requestLine, keeper, null, 200)
                .path("items").findValuesAsText("batchId")).doesNotContain(batch);
        var contract = request(HttpMethod.GET, contractPath, buyer, null, 200);
        assertThat(request(HttpMethod.POST, contractPath + "/close", buyer, closeAction(contract.path("version").asLong(), "结束"), 409)
                .path("receiptStatus").asText()).isEqualTo("CORRECTION_PREPARATION");
        var reverse = closeAction(version, "撤销待更正");
        request(HttpMethod.POST, purchase + "/reverse", buyer, reverse, 409);
        var reverseInbound = closeAction(2, "撤销原仓库入库");
        assertThat(request(HttpMethod.POST, inbound + "/reverse", keeper, reverseInbound, 409)
                .path("code").asText()).isEqualTo("INBOUND_HAS_UNRETURNED_MATERIAL");
        request(HttpMethod.POST, "/warehouse/issues/" + issued.at("/issues/0/issueId").asText() + "/returns", keeper,
                Map.of("version", 2, "requestId", UUID.randomUUID(), "reason", "已交回实物", "lines", List.of(
                        Map.of("issueAllocationId", issued.at("/issues/0/allocations/0/allocationId").asText(), "quantity", "4"))), 201);
        assertThat(request(HttpMethod.POST, inbound + "/reverse", keeper, reverseInbound, 409)
                .path("shortageQuantity").asText()).isEqualTo("3.000");
        request(HttpMethod.POST, "/warehouse/transfers", keeper, warehouseTransferInput(batch, buffer, origin, "3"), 201);
        request(HttpMethod.POST, inbound + "/reverse", keeper, reverseInbound, 200);
        assertThat(request(HttpMethod.POST, preparation + "/cancel", buyer, closeAction(version, "取消"), 409)
                .path("code").asText()).isEqualTo("CORRECTION_PREPARATION_ALREADY_REVERSED");
        var reversed = request(HttpMethod.POST, purchase + "/reverse", buyer, reverse, 200);
        assertThat(reversed.path("status").asText()).isEqualTo("PENDING_CORRECTION");
        assertThat(request(HttpMethod.GET, preparation, buyer, null, 200).at("/history/0/status").asText()).isEqualTo("COMPLETED");
        assertThat(request(HttpMethod.GET, draft, keeper, null, 200).at("/inbound/status").asText()).isEqualTo("INVALIDATED");
        request(HttpMethod.POST, draft + "/confirm", keeper, receiptAction(1), 409);
        assertThat(request(HttpMethod.GET, "/warehouse/pending-receipts/" + id, keeper, null, 200).path("lines").isEmpty()).isTrue();

        var corrected = receiptReturnInput(contract, receipt.path("deliveryNo").asText(), "36", "36", "0", null,
                List.of(allocation(receipt.at("/lines/0/allocations/0/planLineId").asText(), "36")), reversed.path("version").asLong());
        var saved = request(HttpMethod.PUT, purchase, buyer, corrected, 200);
        var pending = request(HttpMethod.POST, purchase + "/submit", buyer, receiptAction(saved.path("version").asLong()), 200);
        assertThat(pending.path("status").asText()).isEqualTo("PENDING_REVIEW");
        request(HttpMethod.POST, "/warehouse/inbounds", keeper, inboundDraft(pending, origin, "36"), 409);
        var accepted = request(HttpMethod.POST, purchase + "/review", buyer, Map.of("version", pending.path("version").asLong(),
                "contractVersion", pending.at("/pendingReview/contractVersion").asLong(), "requestId", UUID.randomUUID(),
                "decision", "ACCEPT", "reason", "核实超量"), 200);
        var rebuilt = request(HttpMethod.POST, warehouseInboundPath(keeper, accepted, origin, "36") + "/confirm", keeper, receiptAction(1), 200);
        assertThat(rebuilt.at("/movements/0/batchId").asText()).isNotEqualTo(batch);
        assertThat(rebuilt.at("/inbound/sourceVersion").asLong()).isEqualTo(accepted.path("version").asLong());
        assertThat(request(HttpMethod.GET, "/warehouse/receipts/" + id + "?sourceVersion=" + version, keeper, null, 200)
                .at("/lines/0/acceptedQuantity").asText()).isEqualTo("35.000");
        assertThat(request(HttpMethod.GET, "/warehouse/receipts/" + id, keeper, null, 200)
                .at("/lines/0/acceptedQuantity").asText()).isEqualTo("36.000");
        assertThat(request(HttpMethod.GET, "/warehouse/receipts/" + id + "/inbounds", buyer, null, 200)
                .path("items").findValuesAsText("status")).containsExactly("CONFIRMED", "REVERSED");
    }

    @Test
    void receiptCorrectionLeavesLastInboundIntactUntilSurplusIsReclassified() {
        var buyer = login("buyer");
        var keeper = login("keeper");
        var reviewer = login("count-reviewer");
        var receipt = warehouseCountReceipt("35");
        long version = receipt.path("version").asLong();
        String purchase = "/purchase/receipts/" + receipt.path("receiptId").asText();
        String prep = purchase + "/correction-preparation";
        var bin = warehouseLocation(keeper, "PREP-SURPLUS");
        String inbound = warehouseInboundPath(keeper, receipt, bin, "20");
        var confirmed = request(HttpMethod.POST, inbound + "/confirm", keeper, receiptAction(1), 200);
        String batch = confirmed.at("/movements/0/batchId").asText();
        adjustCorrectionStock(keeper, reviewer, bin, batch, "21", false);
        request(HttpMethod.POST, prep, buyer, closeAction(version, "核查原批次"), 201);
        var originalReversal = closeAction(2, "冲销原入库");
        var refused = request(HttpMethod.POST, inbound + "/reverse", keeper, originalReversal, 409);
        assertThat(refused.path("code").asText()).isEqualTo("RECEIPT_WAREHOUSE_STOCK_REMAINS");
        assertThat(refused.at("/remainingStock/0/quantity").asText()).isEqualTo("1.000");
        assertThat(request(HttpMethod.GET, inbound, keeper, null, 200).at("/inbound/status").asText()).isEqualTo("CONFIRMED");
        assertThat(request(HttpMethod.GET, prep, buyer, null, 200).at("/preparation/reversalStarted").asBoolean()).isFalse();
        assertThat(request(HttpMethod.POST, prep + "/cancel", buyer, closeAction(version, "先补现场复核"), 200)
                .at("/preparation/status").asText()).isEqualTo("CANCELLED");
        request(HttpMethod.POST, prep, buyer, closeAction(version, "现场复核后继续"), 201);
        adjustCorrectionStock(keeper, reviewer, bin, batch, "20", true);
        request(HttpMethod.POST, inbound + "/reverse", keeper, originalReversal, 200);
        request(HttpMethod.POST, purchase + "/reverse", buyer, closeAction(version, "核对完成"), 200);
        assertThat(request(HttpMethod.GET, "/warehouse/stocks/details?batchId=" + batch, keeper, null, 200)
                .at("/items/0/onHandQuantity").asText()).isEqualTo("0.000");
    }

    private void adjustCorrectionStock(String keeper, String reviewer, JsonNode bin, String batch, String actual, boolean separateSurplus) {
        var count = request(HttpMethod.POST, "/warehouse/counts", keeper,
                Map.of("locationId", bin.path("locationId").asText(), "requestId", UUID.randomUUID()), 201);
        String path = "/warehouse/counts/" + count.at("/count/countId").asText();
        var input = new java.util.HashMap<String, Object>(Map.of("version", 1, "requestId", UUID.randomUUID(), "countedLines",
                List.of(Map.of("countLineId", count.at("/lines/0/countLineId").asText(), "actualQuantity", actual, "reason", "复核批次归属"))));
        if (separateSurplus) input.put("extraLines", List.of(Map.of("specificationId", batch, "actualQuantity", "1", "reason", "独立实物来源暂不明")));
        request(HttpMethod.PUT, path, keeper, input, 200);
        request(HttpMethod.POST, path + "/submit", keeper, receiptAction(2), 200);
        request(HttpMethod.POST, path + "/review", reviewer, countReview(3, "APPROVE", null), 200);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"inbound", "issue", "close"})
    void receiptCorrectionPreparationSerializesAgainstCompetingActions(String operation) throws Exception {
        var buyer = login("buyer");
        var keeper = login("keeper");
        var receipt = warehouseCountReceipt("35");
        var bin = warehouseLocation(keeper, "PREP-RACE");
        String prep = "/purchase/receipts/" + receipt.path("receiptId").asText() + "/correction-preparation";
        String competingPath;
        Map<String, Object> competingInput;
        String competingActor = keeper;
        if ("issue".equals(operation)) {
            var inbound = request(HttpMethod.POST, warehouseInboundPath(keeper, receipt, bin, "10") + "/confirm", keeper, receiptAction(1), 200);
            String batch = inbound.at("/movements/0/batchId").asText();
            var wanted = request(HttpMethod.POST, "/warehouse/material-requests", login("press1"), materialRequestInput("冲压车间", batch, "4"), 201);
            competingPath = "/warehouse/material-requests/" + wanted.at("/request/materialRequestId").asText() + "/issues";
            competingInput = preparationIssue(1, wanted.at("/lines/0/requestLineId").asText(), batch, bin.path("locationId").asText(), "4");
        } else if ("close".equals(operation)) {
            String contractPath = "/purchase/contracts/" + receipt.path("contractId").asText();
            var contract = request(HttpMethod.GET, contractPath, buyer, null, 200);
            competingPath = contractPath + "/close";
            competingInput = closeAction(contract.path("version").asLong(), "供应商交付完毕");
            competingActor = buyer;
        } else {
            competingPath = warehouseInboundPath(keeper, receipt, bin, "10") + "/confirm";
            competingInput = receiptAction(1);
        }
        String actor = competingActor;
        var gate = new CyclicBarrier(2);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var prepare = workers.submit(() -> postTogether("/api/v1" + prep, buyer, closeAction(receipt.path("version").asLong(), "更正核对"), gate));
            var other = workers.submit(() -> postTogether("/api/v1" + competingPath, actor, competingInput, gate));
            var prepared = prepare.get(15, TimeUnit.SECONDS);
            var competed = other.get(15, TimeUnit.SECONDS);
            int result = competed.getStatusCode().value();
            if ("close".equals(operation)) {
                assertThat(List.of(prepared.getStatusCode().value(), result)).contains(409);
                assertThat(prepared.getStatusCode().value() == 201 ? result : prepared.getStatusCode().value()).isEqualTo(409);
                assertThat(result == 200 || prepared.getStatusCode().value() == 201).isTrue();
            } else {
                assertThat(prepared.getStatusCode().value()).isEqualTo(201);
                if (result == 409) assertThat(competed.getBody().path("code").asText()).isEqualTo("RECEIPT_CORRECTION_PREPARATION");
                else assertThat(result).isEqualTo("issue".equals(operation) ? 201 : 200);
                var progress = request(HttpMethod.GET, prep, buyer, null, 200);
                if ("inbound".equals(operation)) assertThat(progress.path("confirmedInbounds").asInt()).isEqualTo(result == 200 ? 1 : 0);
                else assertThat(progress.path("blockedLines").size()).isEqualTo(result == 201 ? 1 : 0);
            }
        } finally {
            workers.shutdownNow();
        }
    }

    private Map<String, Object> preparationIssue(long version, String line, String batch, String bin, String quantity) {
        return Map.of("version", version, "requestId", UUID.randomUUID(),
                "allocations", List.of(Map.of("requestLineId", line, "batchId", batch, "locationId", bin, "quantity", quantity)));
    }

    @Test
    void warehouseConfirmationAndPurchaseReversalCannotBothSucceed() throws Exception {
        var buyer = login("buyer");
        var keeper = login("keeper");
        var plan = approvedContractPlan(buyer, login("reviewer"), "10");
        String planLine = plan.at("/lines/0/planLineId").asText();
        var contract = activateContract(buyer, contractDraft(buyer, contractSupplier(buyer), "10", List.of(allocation(planLine, "10"))), 200);
        var contractPath = "/purchase/contracts/" + contract.path("contractId").asText();
        String deliveryNo = "WH-REVERSE-" + UUID.randomUUID();
        var receipt = submitReceiptDraft(contractPath, login("receiver"), receiptInput(contract, deliveryNo, "10", "10", "0",
                List.of(allocation(planLine, "10"))));
        var draft = request(HttpMethod.POST, "/warehouse/inbounds", keeper, inboundDraft(receipt, warehouseLocation(keeper, "REV"), "10"), 201);
        String inboundPath = "/warehouse/inbounds/" + draft.at("/inbound/inboundId").asText();
        String receiptPath = "/purchase/receipts/" + receipt.path("receiptId").asText();
        var start = new CyclicBarrier(2);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var confirmation = workers.submit(() -> postTogether("/api/v1" + inboundPath + "/confirm", keeper, receiptAction(1), start));
            var reversal = workers.submit(() -> postTogether("/api/v1" + receiptPath + "/reverse", buyer,
                    closeAction(receipt.path("version").asLong(), "更正原磅单"), start));
            int confirmed = confirmation.get(15, TimeUnit.SECONDS).getStatusCode().value();
            int reversed = reversal.get(15, TimeUnit.SECONDS).getStatusCode().value();
            assertThat(List.of(confirmed, reversed)).containsExactlyInAnyOrder(200, 409);
            var stock = request(HttpMethod.GET, "/warehouse/stocks/summary?deliveryNo=" + deliveryNo, keeper, null, 200);
            assertThat(stock.path("total").asInt()).isEqualTo(confirmed == 200 ? 1 : 0);
            assertThat(request(HttpMethod.GET, inboundPath, keeper, null, 200).at("/inbound/status").asText())
                    .isEqualTo(confirmed == 200 ? "CONFIRMED" : "INVALIDATED");
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void warehouseRejectsUnpostedStaleAndZeroSourcesAndRestrictsReceiptTrace() {
        var buyer = login("buyer");
        var keeper = login("keeper");
        var receiver = login("receiver");
        var plan = approvedContractPlan(buyer, login("reviewer"), "40");
        String planLine = plan.at("/lines/0/planLineId").asText();
        var contract = activateContract(buyer, contractDraft(buyer, contractSupplier(buyer), "40",
                List.of(allocation(planLine, "40"))), 200);
        String contractPath = "/purchase/contracts/" + contract.path("contractId").asText();
        String prefix = "WH-STATE-" + UUID.randomUUID().toString().substring(0, 12);
        var pending = submitReceiptDraft(contractPath, receiver, receiptInput(contract, prefix + "-PENDING", "41", "41", "0",
                List.of(allocation(planLine, "41"))));
        assertThat(pending.path("status").asText()).isEqualTo("PENDING_REVIEW");
        var returnedInput = new java.util.HashMap<>(receiptReturnInput(contract, prefix + "-RETURNED", "3", "0", "3", "全退", List.of(), 1));
        returnedInput.remove("version");
        var returned = submitReceiptDraft(contractPath, receiver, returnedInput);
        assertThat(returned.path("status").asText()).isEqualTo("RETURNED");
        var posted = submitReceiptDraft(contractPath, receiver, receiptInput(contract, prefix + "-POSTED", "10", "10", "0",
                List.of(allocation(planLine, "10"))));
        var bin = warehouseLocation(keeper, "STATE");
        var listPath = "/warehouse/pending-receipts?deliveryNo=" + prefix + "&materialCode=COIL-01";
        assertThat(request(HttpMethod.GET, listPath, keeper, null, 200).path("total").asInt()).isEqualTo(1);
        request(HttpMethod.GET, listPath, null, null, 401);
        request(HttpMethod.GET, listPath, buyer, null, 403);
        request(HttpMethod.GET, listPath, login("duty"), null, 403);
        request(HttpMethod.GET, "/warehouse/stocks/summary", buyer, null, 403);
        request(HttpMethod.POST, "/warehouse/inbounds", receiver, inboundDraft(posted, bin, "1"), 403);
        request(HttpMethod.POST, "/warehouse/inbounds", keeper, inboundDraft(pending, bin, "1"), 409);
        request(HttpMethod.POST, "/warehouse/inbounds", keeper, inboundDraft(returned, bin, "1"), 409);
        request(HttpMethod.POST, "/warehouse/inbounds", keeper, inboundDraft(posted, bin, "0.0001"), 400);
        var wrongVersion = inboundDraft(posted, bin, "1");
        wrongVersion.put("sourceVersion", 1);
        request(HttpMethod.POST, "/warehouse/inbounds", keeper, wrongVersion, 409);
        var draft = request(HttpMethod.POST, "/warehouse/inbounds", keeper, inboundDraft(posted, bin, "1"), 201);
        String receiptId = posted.path("receiptId").asText();
        String trace = "/warehouse/receipts/" + receiptId + "/inbounds";
        assertThat(request(HttpMethod.GET, trace, buyer, null, 200).path("total").asInt()).isZero();
        request(HttpMethod.GET, trace, receiver, null, 403);
        var reversal = new java.util.HashMap<>(receiptAction(posted.path("version").asLong()));
        reversal.put("reason", "原磅单待更正");
        request(HttpMethod.POST, "/purchase/receipts/" + receiptId + "/reverse", buyer, reversal, 200);
        assertThat(request(HttpMethod.GET, listPath, keeper, null, 200).path("total").asInt()).isZero();
        var path = "/warehouse/inbounds/" + draft.at("/inbound/inboundId").asText();
        assertThat(request(HttpMethod.GET, path, keeper, null, 200).at("/inbound/status").asText()).isEqualTo("INVALIDATED");
        request(HttpMethod.POST, path + "/confirm", keeper, receiptAction(1), 409);
    }

    @Test
    void warehouseKeepsDifferentSpecificationsOnTheSameSlipApart() {
        var buyer = login("buyer");
        var keeper = login("keeper");
        String materialCode = "WH-SPEC-" + UUID.randomUUID().toString().substring(0, 8);
        var planInput = purchasePlan("规格验收", "10");
        planInput.put("lines", List.of(
                Map.of("materialCode", materialCode, "materialName", "钢卷", "unit", "T", "quantity", "10", "thicknessMm", "1"),
                Map.of("materialCode", materialCode, "materialName", "钢卷", "unit", "T", "quantity", "10", "thicknessMm", "2"),
                Map.of("materialCode", materialCode, "materialName", "钢卷", "unit", "T", "quantity", "10", "thicknessMm", "3")));
        var plan = request(HttpMethod.POST, "/purchase/plans", buyer, planInput, 201);
        var planPath = "/purchase/plans/" + plan.path("planId").asText();
        request(HttpMethod.POST, planPath + "/submit", buyer, receiptAction(1), 200);
        request(HttpMethod.POST, planPath + "/review", login("reviewer"),
                Map.of("version", 2, "requestId", UUID.randomUUID(), "decision", "APPROVE"), 200);
        var sources = List.of(plan.at("/lines/0/planLineId").asText(), plan.at("/lines/1/planLineId").asText(), plan.at("/lines/2/planLineId").asText());
        var contractInput = contractInput(contractSupplier(buyer), "10", List.of(allocation(sources.get(0), "10")));
        contractInput.put("lines", sources.stream().map(source -> Map.of("quantity", "10", "allocations", List.of(allocation(source, "10")))).toList());
        var contract = activateContract(buyer, request(HttpMethod.POST, "/purchase/contracts", buyer, contractInput, 201), 200);
        var contractPath = "/purchase/contracts/" + contract.path("contractId").asText();
        var delivery = "WH-SPEC-" + UUID.randomUUID();
        var receiptLines = List.of(
                Map.of("contractLineId", contract.at("/lines/0/contractLineId").asText(), "weighedQuantity", "4", "acceptedQuantity", "4", "returnedQuantity", "0", "allocations", List.of(allocation(sources.get(0), "4"))),
                Map.of("contractLineId", contract.at("/lines/1/contractLineId").asText(), "weighedQuantity", "5", "acceptedQuantity", "5", "returnedQuantity", "0", "allocations", List.of(allocation(sources.get(1), "5"))),
                Map.of("contractLineId", contract.at("/lines/2/contractLineId").asText(), "weighedQuantity", "3", "acceptedQuantity", "0", "returnedQuantity", "3", "returnReason", "该规格全退", "allocations", List.of()));
        var receipt = submitReceiptDraft(contractPath, login("receiver"), Map.of("deliveryNo", delivery,
                "arrivedAt", "2027-01-18T14:05:00+08:00", "lines", receiptLines));
        var bin = warehouseLocation(keeper, "SPEC");
        var inbound = inboundDraft(receipt, bin, "4");
        var pending = request(HttpMethod.GET, "/warehouse/pending-receipts/" + receipt.path("receiptId").asText(), keeper, null, 200);
        assertThat(pending.path("lines").size()).isEqualTo(2);
        inbound.put("lines", List.of(Map.of("contractLineId", contract.at("/lines/2/contractLineId").asText(),
                "locationId", bin.path("locationId").asText(), "quantity", "1")));
        request(HttpMethod.POST, "/warehouse/inbounds", keeper, inbound, 400);
        inbound.put("lines", java.util.stream.IntStream.range(0, 2).mapToObj(index -> Map.of(
                "contractLineId", contract.at("/lines/" + index + "/contractLineId").asText(),
                "locationId", bin.path("locationId").asText(), "quantity", index == 0 ? "4" : "5")).toList());
        var draft = request(HttpMethod.POST, "/warehouse/inbounds", keeper, inbound, 201);
        request(HttpMethod.POST, "/warehouse/inbounds/" + draft.at("/inbound/inboundId").asText() + "/confirm", keeper, receiptAction(1), 200);
        var summary = request(HttpMethod.GET, "/warehouse/stocks/summary?materialCode=" + materialCode, keeper, null, 200);
        assertThat(summary.path("total").asInt()).isEqualTo(2);
        for (var item : summary.path("items")) {
            for (var view : List.of("summary", "details")) {
                var url = org.springframework.web.util.UriComponentsBuilder.fromUriString(client.getRootUri() + "/api/v1/warehouse/stocks/" + view)
                        .queryParam("specificationKey", "{key}").encode().buildAndExpand(item.path("specificationKey").asText()).toUri();
                var headers = new HttpHeaders();
                headers.setBearerAuth(keeper);
                var response = client.exchange(url, HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class);
                assertThat(response.getStatusCode().value()).isEqualTo(200);
                var filtered = response.getBody();
                assertThat(filtered.path("total").asInt()).isEqualTo(1);
                assertThat(filtered.at("/items/0/onHandQuantity")).isEqualTo(item.path("onHandQuantity"));
            }
        }
    }

    @Test
    void warehouseCountApprovalPostsOnlyTheDifferenceAndSeparatelyAddsOneGainBatch() {
        var keeper = login("keeper");
        var bin = warehouseLocation(keeper, "COUNT-APPROVE");
        var receipt = warehouseCountReceipt("20");
        request(HttpMethod.POST, warehouseInboundPath(keeper, receipt, bin, "20") + "/confirm", keeper, receiptAction(1), 200);
        var draft = request(HttpMethod.POST, "/warehouse/counts", keeper,
                Map.of("locationId", bin.path("locationId").asText(), "requestId", UUID.randomUUID()), 201);
        String id = draft.at("/count/countId").asText();
        String path = "/warehouse/counts/" + id;
        request(HttpMethod.PUT, path, keeper, Map.of("version", 1, "requestId", UUID.randomUUID(), "countedLines",
                List.of(Map.of("countLineId", draft.at("/lines/0/countLineId").asText(), "actualQuantity", "19.8", "reason", "现场短少")),
                "extraLines", List.of(Map.of("specification", Map.of("materialCode", "GAIN-COLD", "materialName", "盘盈冷轧卷", "unit", "T"),
                        "actualQuantity", "0.4", "reason", "现场有卷，暂无来源"))), 200);
        var pending = request(HttpMethod.POST, path + "/submit", keeper, receiptAction(2), 200);
        assertThat(pending.at("/count/status").asText()).isEqualTo("PENDING_REVIEW");
        assertThat(pending.at("/count/submittedByName").asText()).isEqualTo("keeper");
        assertThat(pending.at("/count/locationFrozen").asBoolean()).isTrue();
        var approved = request(HttpMethod.POST, path + "/review", login("admin"),
                Map.of("version", 3, "requestId", UUID.randomUUID(), "decision", "APPROVE", "reason", "现场复核一致"), 200);
        assertThat(approved.at("/count/status").asText()).isEqualTo("APPROVED");
        assertThat(approved.at("/count/locationFrozen").asBoolean()).isFalse();
        assertThat(approved.at("/review/reviewerName").asText()).isEqualTo("admin");
        assertThat(approved.path("adjustments").findValuesAsText("quantity")).containsExactlyInAnyOrder("-0.200", "0.400");
        assertThat(approved.path("adjustments").findValuesAsText("reason")).containsExactlyInAnyOrder("现场短少", "现场有卷，暂无来源");
        var stock = request(HttpMethod.GET, "/warehouse/stocks/details?locationId=" + bin.path("locationId").asText(), keeper, null, 200);
        assertThat(stock.path("items").findValuesAsText("onHandQuantity")).containsExactlyInAnyOrder("19.800", "0.400");
        var gain = stock.path("items").valueStream().filter(item -> item.path("countId").asText().equals(id)).findFirst().orElseThrow();
        assertThat(gain.path("deliveryNo").isNull()).isTrue();
        assertThat(gain.path("batchId")).isEqualTo(approved.at("/extraLines/0/batchId"));
        var next = request(HttpMethod.POST, "/warehouse/counts", keeper,
                Map.of("locationId", bin.path("locationId").asText(), "requestId", UUID.randomUUID()), 201);
        assertThat(next.path("lines").findValuesAsText("bookQuantity")).containsExactlyInAnyOrder("19.800", "0.400");
        var registered = request(HttpMethod.GET, "/warehouse/material-specs?keyword=GAIN-COLD&unit=T", keeper, null, 200);
        String nextPath = "/warehouse/counts/" + next.at("/count/countId").asText();
        var nextDraft = request(HttpMethod.PUT, nextPath, keeper, Map.of("version", 1, "requestId", UUID.randomUUID(),
                "extraLines", List.of(Map.of("specificationId", registered.at("/items/0/specificationId").asText(),
                        "actualQuantity", "1.1", "reason", "同规格账外实物"))), 200);
        assertThat(nextDraft.at("/extraLines/0/specification")).isEqualTo(approved.at("/extraLines/0/specification"));
        request(HttpMethod.POST, nextPath + "/cancel", keeper, closeAction(2, "结束复盘验收"), 200);
    }

    @Test
    void warehouseCountRejectsSelfReviewAndKeepsBalancesWhenAnotherReviewerRejects() {
        var admin = login("admin");
        var reviewer = login("count-reviewer");
        var keeper = login("keeper");
        var bin = warehouseLocation(keeper, "COUNT-REJECT");
        String locationId = bin.path("locationId").asText();
        var pending = warehouseVariance(admin, bin, false);
        String path = "/warehouse/counts/" + pending.at("/count/countId").asText();
        assertThat(request(HttpMethod.GET, "/warehouse/counts?status=PENDING_REVIEW&locationId=" + locationId, reviewer, null, 200)
                .path("total").asInt()).isEqualTo(1);
        request(HttpMethod.GET, path, login("reviewer"), null, 403);
        request(HttpMethod.POST, path + "/review", keeper, countReview(3, "APPROVE", null), 403);
        assertThat(request(HttpMethod.POST, path + "/review", admin, countReview(3, "APPROVE", null), 403)
                .path("code").asText()).isEqualTo("COUNT_SELF_REVIEW");
        request(HttpMethod.POST, path + "/cancel", admin, closeAction(3, "已提审"), 409);
        request(HttpMethod.POST, path + "/review", reviewer, countReview(3, "REJECT", null), 400);
        var rejected = request(HttpMethod.POST, path + "/review", reviewer, countReview(3, "REJECT", "需要重新过磅"), 200);
        assertThat(rejected.at("/count/status").asText()).isEqualTo("REJECTED");
        assertThat(rejected.at("/count/locationFrozen").asBoolean()).isFalse();
        assertThat(rejected.at("/review/reason").asText()).isEqualTo("需要重新过磅");
        assertThat(rejected.path("adjustments").size()).isZero();
        var next = request(HttpMethod.POST, "/warehouse/counts", keeper, Map.of("locationId", locationId, "requestId", UUID.randomUUID()), 201);
        assertThat(next.at("/lines/0/bookQuantity").asText()).isEqualTo("20.000");
        assertThat(next.at("/lines/0/actualQuantity").isNull()).isTrue();
        request(HttpMethod.POST, "/warehouse/counts/" + next.at("/count/countId").asText() + "/cancel", keeper,
                closeAction(1, "结束驳回复盘验收"), 200);
    }

    @Test
    void warehouseCountConcurrentReviewsAndReplayOnlyPostOneAdjustment() throws Exception {
        var keeper = login("keeper");
        var actors = List.of(login("admin"), login("count-reviewer"));
        var pending = warehouseVariance(keeper, warehouseLocation(keeper, "COUNT-REVIEW-RACE"), false);
        String id = pending.at("/count/countId").asText();
        String path = "/warehouse/counts/" + id + "/review";
        var commands = List.of(countReview(3, "APPROVE", "复核一"), countReview(3, "APPROVE", "复核二"));
        var start = new CyclicBarrier(2);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var attempts = java.util.stream.IntStream.range(0, 2).mapToObj(index -> workers.submit(() ->
                    postTogether("/api/v1" + path, actors.get(index), commands.get(index), start))).toList();
            var results = List.of(attempts.get(0).get(20, TimeUnit.SECONDS), attempts.get(1).get(20, TimeUnit.SECONDS));
            assertThat(results.stream().map(item -> item.getStatusCode().value()).toList()).containsExactlyInAnyOrder(200, 409);
            int winner = results.get(0).getStatusCode().value() == 200 ? 0 : 1;
            assertThat(request(HttpMethod.POST, path, actors.get(winner), commands.get(winner), 200)).isEqualTo(results.get(winner).getBody());
            var altered = new java.util.HashMap<>(commands.get(winner));
            altered.put("reason", "修改意见后重试");
            assertThat(request(HttpMethod.POST, path, actors.get(winner), altered, 409).path("code").asText()).isEqualTo("REQUEST_ID_CONFLICT");
            assertThat(request(HttpMethod.GET, "/warehouse/stock-movements?sourceType=COUNT_ADJUSTMENT&sourceId=" + id, keeper,
                    null, 200).path("total").asInt()).isEqualTo(1);
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void warehouseCountReviewFailureRollsBackStockGainAuditAndUnfreeze() {
        var keeper = login("keeper");
        var reviewer = login("count-reviewer");
        var bin = warehouseLocation(keeper, "COUNT-ROLLBACK");
        var pending = warehouseVariance(keeper, bin, true);
        String id = UUID.fromString(pending.at("/count/countId").asText()).toString();
        String path = "/warehouse/counts/" + id;
        var command = countReview(3, "APPROVE", null);
        jdbc.sql("ALTER TABLE warehouse_action ADD CONSTRAINT test_count_review_posting CHECK (action <> 'REVIEW_COUNT' OR target_id <> '" + id + "')").update();
        try {
            request(HttpMethod.POST, path + "/review", reviewer, command, 500);
            var unchanged = request(HttpMethod.GET, path, keeper, null, 200);
            assertThat(unchanged.at("/count/status").asText()).isEqualTo("PENDING_REVIEW");
            assertThat(unchanged.at("/count/locationFrozen").asBoolean()).isTrue();
            assertThat(unchanged.path("review").isNull()).isTrue();
            assertThat(unchanged.at("/extraLines/0/batchId").isNull()).isTrue();
            var stock = request(HttpMethod.GET, "/warehouse/stocks/details?locationId=" + bin.path("locationId").asText(), keeper, null, 200);
            assertThat(stock.path("items").findValuesAsText("onHandQuantity")).containsExactly("20.000");
            assertThat(request(HttpMethod.GET, "/warehouse/stock-movements?sourceId=" + id, keeper, null, 200).path("total").asInt()).isZero();
        } finally {
            jdbc.sql("ALTER TABLE warehouse_action DROP CHECK test_count_review_posting").update();
        }
        assertThat(request(HttpMethod.POST, path + "/review", reviewer, command, 200).path("adjustments").size()).isEqualTo(2);
    }

    private JsonNode warehouseVariance(String actor, JsonNode bin, boolean gain) {
        var receipt = warehouseCountReceipt("20");
        request(HttpMethod.POST, warehouseInboundPath(actor, receipt, bin, "20") + "/confirm", actor, receiptAction(1), 200);
        var count = request(HttpMethod.POST, "/warehouse/counts", actor,
                Map.of("locationId", bin.path("locationId").asText(), "requestId", UUID.randomUUID()), 201);
        String path = "/warehouse/counts/" + count.at("/count/countId").asText();
        var body = new java.util.HashMap<String, Object>(receiptAction(1));
        body.put("countedLines", List.of(Map.of("countLineId", count.at("/lines/0/countLineId").asText(),
                "actualQuantity", "19.8", "reason", "现场短少")));
        if (gain) body.put("extraLines", List.of(Map.of("specification", Map.of("materialCode", "ROLLBACK-GAIN", "materialName", "盘盈卷", "unit", "T"),
                "actualQuantity", "0.4", "reason", "现场有卷，暂无来源")));
        request(HttpMethod.PUT, path, actor, body, 200);
        return request(HttpMethod.POST, path + "/submit", actor, receiptAction(2), 200);
    }

    private Map<String, Object> countReview(int version, String decision, String reason) {
        var body = new java.util.HashMap<>(closeAction(version, reason));
        body.put("decision", decision);
        return body;
    }

    @Test
    void warehouseCountAllowsOneActiveCountAndOnlyItsStarterCanCancel() throws Exception {
        var keeper = login("keeper");
        var admin = login("admin");
        var bin = warehouseLocation(keeper, "COUNT-OWNER");
        var locationId = bin.path("locationId").asText();
        var receipt = warehouseCountReceipt("5");
        request(HttpMethod.POST, warehouseInboundPath(keeper, receipt, bin, "5") + "/confirm", keeper, receiptAction(1), 200);
        var gate = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(() -> postTogether("/api/v1/warehouse/counts", keeper,
                    Map.of("locationId", locationId, "requestId", UUID.randomUUID()), gate));
            var b = pool.submit(() -> postTogether("/api/v1/warehouse/counts", admin,
                    Map.of("locationId", locationId, "requestId", UUID.randomUUID()), gate));
            var first = a.get(20, TimeUnit.SECONDS);
            var second = b.get(20, TimeUnit.SECONDS);
            assertThat(List.of(first.getStatusCode().value(), second.getStatusCode().value())).containsExactlyInAnyOrder(201, 409);
            boolean keeperStarted = first.getStatusCode().value() == 201;
            var started = (keeperStarted ? first : second).getBody();
            var rejected = (keeperStarted ? second : first).getBody();
            String starter = keeperStarted ? keeper : admin;
            String other = keeperStarted ? admin : keeper;
            var countId = started.at("/count/countId").asText();
            assertThat(rejected.path("countId").asText()).isEqualTo(countId);
            String path = "/warehouse/counts/" + countId;
            var line = started.at("/lines/0/countLineId").asText();
            request(HttpMethod.PUT, path, starter, Map.of("version", 1, "requestId", UUID.randomUUID(),
                    "countedLines", List.of(Map.of("countLineId", line, "actualQuantity", "0"))), 400);
            request(HttpMethod.PUT, path, starter, Map.of("version", 1, "requestId", UUID.randomUUID(),
                    "countedLines", List.of(Map.of("countLineId", line, "actualQuantity", "0", "reason", "现场尚未找到实物"))), 200);
            var cancel = closeAction(2, "交班后重新核点");
            request(HttpMethod.POST, path + "/cancel", other, cancel, 403);
            request(HttpMethod.POST, path + "/cancel", starter, receiptAction(2), 400);
            var ended = request(HttpMethod.POST, path + "/cancel", starter, cancel, 200);
            assertThat(ended.at("/count/status").asText()).isEqualTo("CANCELLED");
            assertThat(ended.at("/count/locationFrozen").asBoolean()).isFalse();
            assertThat(ended.at("/count/cancelReason").asText()).isEqualTo("交班后重新核点");

            var next = request(HttpMethod.POST, "/warehouse/counts", other, Map.of("locationId", locationId, "requestId", UUID.randomUUID()), 201);
            assertThat(next.at("/lines/0/bookQuantity").asText()).isEqualTo("5.000");
            assertThat(next.at("/lines/0/actualQuantity").isNull()).isTrue();
            assertThat(request(HttpMethod.POST, path + "/cancel", starter, cancel, 200)).isEqualTo(ended);
            var active = request(HttpMethod.GET, "/warehouse/counts?status=COUNTING&locationId=" + locationId, keeper, null, 200);
            assertThat(active.path("total").asInt()).isEqualTo(1);
            assertThat(active.at("/items/0/locationFrozen").asBoolean()).isTrue();
            request(HttpMethod.POST, "/warehouse/counts/" + next.at("/count/countId").asText() + "/cancel",
                    other, closeAction(1, "结束测试盘点"), 200);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void warehouseCountAndInboundSerializeTheSnapshotAndPosting() throws Exception {
        var keeper = login("keeper");
        var bin = warehouseLocation(keeper, "COUNT-RACE");
        var locationId = bin.path("locationId").asText();
        var receipt = warehouseCountReceipt("8");
        String path = warehouseInboundPath(keeper, receipt, bin, "8");
        var gate = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(() -> postTogether("/api/v1/warehouse/counts", keeper,
                    Map.of("locationId", locationId, "requestId", UUID.randomUUID()), gate));
            var b = pool.submit(() -> postTogether("/api/v1" + path + "/confirm", keeper, receiptAction(1), gate));
            var started = a.get(20, TimeUnit.SECONDS);
            var confirmed = b.get(20, TimeUnit.SECONDS);
            assertThat(started.getStatusCode().value()).isEqualTo(201);
            var count = started.getBody();
            var inbound = request(HttpMethod.GET, path, keeper, null, 200);
            if (confirmed.getStatusCode().value() == 200) {
                assertThat(count.at("/lines/0/bookQuantity").asText()).isEqualTo("8.000");
                assertThat(inbound.path("movements").size()).isEqualTo(1);
            } else {
                assertThat(confirmed.getStatusCode().value()).isEqualTo(409);
                assertThat(confirmed.getBody().path("code").asText()).isEqualTo("LOCATION_FROZEN");
                assertThat(count.path("lines").isEmpty()).isTrue();
                assertThat(inbound.path("movements").isEmpty()).isTrue();
            }
            request(HttpMethod.POST, "/warehouse/counts/" + count.at("/count/countId").asText() + "/cancel", keeper,
                    closeAction(1, "结束并发验收"), 200);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void warehouseCountFreezesOnlyItsBinAndCompletesAfterEveryLineMatches() {
        var keeper = login("keeper");
        var a01 = warehouseLocation(keeper, "COUNT-A01");
        var a02 = warehouseLocation(keeper, "COUNT-A02");
        var a01Id = a01.path("locationId").asText();
        var first = warehouseCountReceipt("10");
        var second = warehouseCountReceipt("4");
        String waiting = warehouseInboundPath(keeper, first, a01, "1");
        request(HttpMethod.POST, warehouseInboundPath(keeper, first, a01, "5") + "/confirm", keeper, receiptAction(1), 200);
        request(HttpMethod.POST, warehouseInboundPath(keeper, second, a01, "4") + "/confirm", keeper, receiptAction(1), 200);
        var start = Map.of("locationId", a01Id, "requestId", UUID.randomUUID(), "note", "交班核对");
        var count = request(HttpMethod.POST, "/warehouse/counts", keeper, start, 201);
        assertThat(count.at("/count/locationFrozen").asBoolean()).isTrue();
        assertThat(count.path("lines").size()).isEqualTo(2);
        assertThat(count.path("lines").findValuesAsText("bookQuantity")).containsExactlyInAnyOrder("5.000", "4.000");
        assertThat(request(HttpMethod.POST, "/warehouse/counts", keeper, start, 201)).isEqualTo(count);
        String path = "/warehouse/counts/" + count.at("/count/countId").asText();
        var stock = request(HttpMethod.GET, "/warehouse/stocks/details?locationId=" + a01Id, keeper, null, 200).at("/items/0");
        assertThat(stock.path("locationFrozen").asBoolean()).isTrue();
        assertThat(stock.path("availableQuantity").asText()).isEqualTo("0.000");
        assertThat(request(HttpMethod.POST, waiting + "/confirm", keeper, receiptAction(1), 409).path("code").asText())
                .isEqualTo("LOCATION_FROZEN");
        request(HttpMethod.POST, warehouseInboundPath(keeper, first, a02, "2") + "/confirm", keeper, receiptAction(1), 200);

        var firstLine = count.at("/lines/0");
        var finalLine = count.at("/lines/1");
        var notes = List.of(Map.of("receiptId", first.path("receiptId").asText(),
                "contractLineId", first.at("/lines/0/contractLineId").asText(), "quantity", "2", "note", "现场已到，待办理入库"));
        var saved = request(HttpMethod.PUT, path, keeper, Map.of("version", 1, "requestId", UUID.randomUUID(),
                "countedLines", List.of(countLine(firstLine)), "pendingReceiptNotes", notes), 200);
        assertThat(saved.at("/pendingReceiptNotes/0/deliveryNo")).isEqualTo(first.path("deliveryNo"));
        assertThat(request(HttpMethod.POST, path + "/submit", keeper, receiptAction(2), 409).path("code").asText())
                .isEqualTo("COUNT_INCOMPLETE");
        assertThat(request(HttpMethod.GET, "/warehouse/pending-receipts/" + first.path("receiptId").asText(), keeper, null, 200)
                .at("/lines/0/remainingQuantity").asText()).isEqualTo("3.000");
        request(HttpMethod.POST, warehouseInboundPath(keeper, first, a02, "2") + "/confirm", keeper, receiptAction(1), 200);
        request(HttpMethod.PUT, path, keeper, Map.of("version", 2, "requestId", UUID.randomUUID(),
                "countedLines", List.of(countLine(finalLine)), "pendingReceiptNotes", notes), 200);
        var submit = receiptAction(3);
        var completed = request(HttpMethod.POST, path + "/submit", keeper, submit, 200);
        assertThat(completed.at("/count/status").asText()).isEqualTo("COMPLETED");
        assertThat(completed.at("/count/locationFrozen").asBoolean()).isFalse();
        assertThat(request(HttpMethod.POST, path + "/submit", keeper, submit, 200)).isEqualTo(completed);
        request(HttpMethod.POST, waiting + "/confirm", keeper, receiptAction(1), 200);
        var history = request(HttpMethod.GET, "/warehouse/counts?status=COMPLETED&locationId=" + a01Id, keeper, null, 200);
        assertThat(history.at("/items/0/countId")).isEqualTo(count.at("/count/countId"));
        assertThat(request(HttpMethod.GET, path, keeper, null, 200).path("lines").findValuesAsText("bookQuantity"))
                .containsExactlyInAnyOrder("5.000", "4.000");
    }

    @Test
    void warehouseTransferPostsPairedMovementsAndCanBeTracedFromBothBins() {
        var keeper = login("keeper");
        var from = warehouseLocation(keeper, "TRANSFER-A01");
        var to = warehouseLocation(keeper, "TRANSFER-A02");
        var receipt = warehouseCountReceipt("15");
        String deliveryNo = receipt.path("deliveryNo").asText();
        var inbound = request(HttpMethod.POST, warehouseInboundPath(keeper, receipt, from, "12") + "/confirm",
                keeper, receiptAction(1), 200);
        request(HttpMethod.POST, warehouseInboundPath(keeper, receipt, to, "3") + "/confirm", keeper, receiptAction(1), 200);
        String batchId = inbound.at("/movements/0/batchId").asText();
        var body = warehouseTransferInput(batchId, from, to, "5");
        body.put("note", "移到靠线库位");
        var transfer = request(HttpMethod.POST, "/warehouse/transfers", keeper, body, 201);
        String transferId = transfer.path("transferId").asText();
        assertThat(transferId).isNotBlank();
        assertThat(transfer.path("note").asText()).isEqualTo("移到靠线库位");
        assertThat(transfer.path("quantity").asText()).isEqualTo("5.000");
        assertThat(transfer.path("targetBalance").asText()).isEqualTo("8.000");
        assertThat(transfer.path("movements").findValuesAsText("quantity")).containsExactly("-5.000", "5.000");
        assertThat(transfer.path("movements").findValuesAsText("actorName")).containsExactly("keeper", "keeper");
        assertThat(transfer.path("movements").findValuesAsText("deliveryNo")).containsExactly(deliveryNo, deliveryNo);
        assertThat(request(HttpMethod.POST, "/warehouse/transfers", keeper, body, 201)).isEqualTo(transfer);
        body.put("quantity", "4");
        assertThat(request(HttpMethod.POST, "/warehouse/transfers", keeper, body, 409).path("code").asText())
                .isEqualTo("REQUEST_ID_CONFLICT");
        for (var location : List.of(from, to)) {
            String locationId = location.path("locationId").asText();
            var movement = request(HttpMethod.GET, "/warehouse/stock-movements?sourceType=TRANSFER&batchId=" + batchId
                    + "&locationId=" + locationId, keeper, null, 200);
            assertThat(movement.path("total").asInt()).isEqualTo(1);
            assertThat(movement.at("/items/0/sourceId").asText()).isEqualTo(transferId);
            assertThat(request(HttpMethod.GET, "/warehouse/transfers/" + movement.at("/items/0/sourceId").asText(),
                    keeper, null, 200)).isEqualTo(transfer);
            var stock = request(HttpMethod.GET, "/warehouse/stocks/details?batchId=" + batchId + "&locationId=" + locationId,
                    keeper, null, 200);
            assertThat(stock.at("/items/0/onHandQuantity").asText()).isEqualTo(location.equals(from) ? "7.000" : "8.000");
            assertThat(stock.at("/items/0/deliveryNo").asText()).isEqualTo(deliveryNo);
        }
        var summary = request(HttpMethod.GET, "/warehouse/stocks/summary?deliveryNo=" + deliveryNo, keeper, null, 200);
        assertThat(summary.at("/items/0/onHandQuantity").asText()).isEqualTo("15.000");
    }

    @Test
    void warehouseTransferRejectsInvalidOrFrozenBinsAndKeepsBothBalances() {
        var keeper = login("keeper");
        var from = warehouseLocation(keeper, "TRANSFER-CHECK-FROM");
        var to = warehouseLocation(keeper, "TRANSFER-CHECK-TO");
        var receipt = warehouseCountReceipt("15");
        var inbound = request(HttpMethod.POST, warehouseInboundPath(keeper, receipt, from, "12") + "/confirm",
                keeper, receiptAction(1), 200);
        request(HttpMethod.POST, warehouseInboundPath(keeper, receipt, to, "3") + "/confirm", keeper, receiptAction(1), 200);
        String batchId = inbound.at("/movements/0/batchId").asText();
        String path = "/warehouse/transfers";
        var body = warehouseTransferInput(batchId, from, to, "5");
        request(HttpMethod.POST, path, login("buyer"), body, 403);
        request(HttpMethod.POST, path, login("count-reviewer"), body, 403);
        request(HttpMethod.POST, path, keeper, warehouseTransferInput(batchId, from, from, "5"), 400);
        var shortage = request(HttpMethod.POST, path, keeper, warehouseTransferInput(batchId, from, to, "13"), 409);
        assertThat(shortage.path("code").asText()).isEqualTo("TRANSFER_INSUFFICIENT_STOCK");
        assertThat(shortage.path("remainingQuantity").asText()).isEqualTo("12.000");
        for (var location : List.of(from, to)) {
            String binId = location.path("locationId").asText();
            var count = request(HttpMethod.POST, "/warehouse/counts", keeper,
                    Map.of("locationId", binId, "requestId", UUID.randomUUID()), 201);
            var frozen = request(HttpMethod.POST, path, keeper, body, 409);
            assertThat(frozen.path("code").asText()).isEqualTo("LOCATION_FROZEN");
            assertThat(frozen.path("locationId").asText()).isEqualTo(binId);
            request(HttpMethod.POST, "/warehouse/counts/" + count.at("/count/countId").asText() + "/cancel", keeper,
                    closeAction(1, "完成冻结验收"), 200);
            var stock = request(HttpMethod.GET, "/warehouse/stocks/details?batchId=" + batchId + "&locationId=" + binId,
                    keeper, null, 200);
            assertThat(stock.at("/items/0/onHandQuantity").asText()).isEqualTo(location.equals(from) ? "12.000" : "3.000");
        }
        var changes = request(HttpMethod.GET, "/warehouse/stock-movements?batchId=" + batchId, keeper, null, 200);
        assertThat(changes.path("items").findValuesAsText("sourceType")).containsExactly("PURCHASE_INBOUND", "PURCHASE_INBOUND");
    }

    @Test
    void warehouseTransferSerializesCompetingRequestsForTheSameStock() throws Exception {
        var keeper = login("keeper");
        var from = warehouseLocation(keeper, "TRANSFER-RACE-FROM");
        var firstTarget = warehouseLocation(keeper, "TRANSFER-RACE-FIRST");
        var secondTarget = warehouseLocation(keeper, "TRANSFER-RACE-SECOND");
        var receipt = warehouseCountReceipt("12");
        var inbound = request(HttpMethod.POST, warehouseInboundPath(keeper, receipt, from, "12") + "/confirm",
                keeper, receiptAction(1), 200);
        String batchId = inbound.at("/movements/0/batchId").asText();
        String path = client.getRootUri() + "/api/v1/warehouse/transfers";
        var barrier = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> postTogether(path, keeper, warehouseTransferInput(batchId, from, firstTarget, "8"), barrier));
            var second = pool.submit(() -> postTogether(path, keeper, warehouseTransferInput(batchId, from, secondTarget, "8"), barrier));
            assertThat(List.of(first.get(10, TimeUnit.SECONDS).getStatusCode().value(),
                    second.get(10, TimeUnit.SECONDS).getStatusCode().value())).containsExactlyInAnyOrder(201, 409);
        } finally {
            pool.shutdownNow();
        }
        var stock = request(HttpMethod.GET, "/warehouse/stocks/details?batchId=" + batchId, keeper, null, 200);
        assertThat(stock.path("items").findValuesAsText("onHandQuantity")).containsExactlyInAnyOrder("4.000", "8.000");
        var changes = request(HttpMethod.GET, "/warehouse/stock-movements?sourceType=TRANSFER&batchId=" + batchId, keeper, null, 200);
        assertThat(changes.path("items").findValuesAsText("quantity")).containsExactlyInAnyOrder("-8.000", "8.000");
        assertThat(changes.path("items").findValuesAsText("sourceId").stream().distinct()).hasSize(1);
    }

    @Test
    void warehouseTransferPreservesTheOriginalCountOfAGainBatch() {
        var keeper = login("keeper");
        var from = warehouseLocation(keeper, "TRANSFER-GAIN-FROM");
        var to = warehouseLocation(keeper, "TRANSFER-GAIN-TO");
        var count = warehouseVariance(keeper, from, true);
        String countId = count.at("/count/countId").asText();
        String countNumber = count.at("/count/number").asText();
        var approved = request(HttpMethod.POST, "/warehouse/counts/" + countId + "/review", login("count-reviewer"),
                countReview(3, "APPROVE", "已复核账外批次"), 200);
        String batchId = approved.at("/extraLines/0/batchId").asText();
        var transfer = request(HttpMethod.POST, "/warehouse/transfers", keeper,
                warehouseTransferInput(batchId, from, to, "0.2"), 201);
        assertThat(transfer.path("movements").findValuesAsText("originCountId")).containsExactly(countId, countId);
        assertThat(transfer.path("movements").findValuesAsText("originCountNumber")).containsExactly(countNumber, countNumber);
        var detail = request(HttpMethod.GET, "/warehouse/stocks/details?batchId=" + batchId + "&locationId="
                + to.path("locationId").asText(), keeper, null, 200);
        assertThat(detail.at("/items/0/countId").asText()).isEqualTo(countId);
        assertThat(detail.at("/items/0/onHandQuantity").asText()).isEqualTo("0.200");
    }

    @Test
    void warehouseMaterialRequestsFromTwoDepartmentsDoNotReserveStock() {
        var press = login("press1");
        var machining = login("machining1");
        var keeper = login("keeper");
        String code = "MAT-" + UUID.randomUUID();
        stockedRequestMaterial(keeper, code);
        var candidates = request(HttpMethod.GET, "/warehouse/material-specs?keyword=" + code, press, null, 200);
        String specId = candidates.at("/items/0/specificationId").asText();
        assertThat(candidates.at("/items/0/availableQuantity").asText()).isEqualTo("10.000");

        String endpoint = "/warehouse/material-requests";
        var pressBody = materialRequestInput("冲压车间", specId, "7");
        var pressed = request(HttpMethod.POST, endpoint, press, pressBody, 201);
        var machined = request(HttpMethod.POST, endpoint, machining, materialRequestInput("机加工车间", specId, "7"), 201);
        assertThat(request(HttpMethod.POST, endpoint, press, pressBody, 201)).isEqualTo(pressed);
        assertThat(pressed.at("/request/department").asText()).isEqualTo("冲压车间");
        assertThat(pressed.at("/request/requestedByName").asText()).isEqualTo("press1");
        assertThat(pressed.at("/lines/0/pendingQuantity").asText()).isEqualTo("7.000");
        assertThat(pressed.at("/history/0/action").asText()).isEqualTo("SUBMITTED");
        assertThat(machined.at("/request/number")).isNotEqualTo(pressed.at("/request/number"));
        assertThat(machined.at("/lines/0/pendingQuantity").asText()).isEqualTo("7.000");
        var stock = request(HttpMethod.GET, "/warehouse/stocks/summary?materialCode=" + code, press, null, 200);
        assertThat(stock.at("/items/0/availableQuantity").asText()).isEqualTo("10.000");
        assertThat(stock.at("/items/0").has("onHandQuantity")).isFalse();
    }

    @Test
    void warehouseMaterialRequestsEnforceDepartmentAndOriginalApplicant() {
        var press = login("press1");
        var peer = login("press2");
        var machining = login("machining1");
        var admin = login("admin");
        var keeper = login("keeper");
        String code = "SCOPE-" + UUID.randomUUID();
        var bin = stockedRequestMaterial(keeper, code);
        String endpoint = "/warehouse/material-requests";
        String specId = request(HttpMethod.GET, "/warehouse/material-specs?keyword=" + code, press, null, 200)
                .at("/items/0/specificationId").asText();
        var departments = request(HttpMethod.GET, endpoint + "/departments", press, null, 200);
        assertThat(departments.path("departments").size()).isOne();
        assertThat(departments.at("/departments/0").asText()).isEqualTo("冲压车间");
        String label = "领料部门验收-" + UUID.randomUUID();
        var ownBody = materialRequestInput("冲压车间", specId, "7");
        ownBody.put("purpose", label);
        var adminBody = materialRequestInput("机加工车间", specId, "1");
        adminBody.put("purpose", label);
        var own = request(HttpMethod.POST, endpoint, press, ownBody, 201);
        var other = request(HttpMethod.POST, endpoint, admin, adminBody, 201);
        assertThat(other.at("/history/0/actorName").asText()).isEqualTo("admin");
        String search = endpoint + "?status=PENDING_ISSUE&keyword=" + label;
        assertThat(request(HttpMethod.GET, search, press, null, 200).path("items").findValuesAsText("number"))
                .containsExactly(own.at("/request/number").asText());
        assertThat(request(HttpMethod.GET, search, machining, null, 200).path("items").findValuesAsText("number"))
                .containsExactly(other.at("/request/number").asText());
        assertThat(request(HttpMethod.GET, search, keeper, null, 200).path("total").asInt()).isEqualTo(2);
        request(HttpMethod.GET, search + "&department=机加工车间", press, null, 403);
        request(HttpMethod.POST, endpoint, press, materialRequestInput("机加工车间", specId, "1"), 403);
        request(HttpMethod.POST, endpoint, keeper, materialRequestInput("冲压车间", specId, "1"), 403);
        request(HttpMethod.GET, "/warehouse/stocks/details", press, null, 403);
        request(HttpMethod.GET, "/warehouse/stock-movements", press, null, 403);
        request(HttpMethod.GET, "/warehouse/stocks/summary?locationId=" + bin.path("locationId").asText(), press, null, 403);

        String path = endpoint + "/" + own.at("/request/materialRequestId").asText();
        var command = closeAction(1, "工单改期");
        request(HttpMethod.GET, path, machining, null, 404);
        request(HttpMethod.POST, path + "/cancel", machining, command, 404);
        assertThat(request(HttpMethod.GET, path, peer, null, 200).path("canCancel").asBoolean()).isFalse();
        request(HttpMethod.POST, path + "/cancel", peer, command, 403);
        request(HttpMethod.POST, path + "/cancel", admin, command, 403);
        request(HttpMethod.POST, path + "/cancel", press, receiptAction(1), 400);
        var cancelled = request(HttpMethod.POST, path + "/cancel", press, command, 200);
        assertThat(cancelled.at("/request/status").asText()).isEqualTo("CANCELLED");
        assertThat(cancelled.at("/lines/0/pendingQuantity").asText()).isEqualTo("0.000");
        assertThat(cancelled.at("/history/1/reason").asText()).isEqualTo("工单改期");
        assertThat(cancelled.at("/history/1/actorName").asText()).isEqualTo("press1");
        assertThat(request(HttpMethod.POST, path + "/cancel", press, command, 200)).isEqualTo(cancelled);
        request(HttpMethod.POST, path + "/cancel", press, closeAction(2, "再撤一次"), 409);
        assertThat(request(HttpMethod.GET, search, keeper, null, 200).path("total").asInt()).isOne();
    }

    @Test
    void warehouseMaterialRequestsAcceptRegisteredZeroStockAndRejectInvalidLinesAtomically() {
        var press = login("press1");
        var keeper = login("keeper");
        String code = "ZERO-" + UUID.randomUUID();
        var bin = stockedRequestMaterial(keeper, code);
        var count = request(HttpMethod.POST, "/warehouse/counts", keeper, Map.of("locationId", bin.path("locationId").asText(),
                "requestId", UUID.randomUUID()), 201);
        String countPath = "/warehouse/counts/" + count.at("/count/countId").asText();
        request(HttpMethod.PUT, countPath, keeper, Map.of("version", 1, "requestId", UUID.randomUUID(), "countedLines",
                List.of(Map.of("countLineId", count.at("/lines/0/countLineId").asText(), "actualQuantity", "0", "reason", "验收零库存"))), 200);
        request(HttpMethod.POST, countPath + "/submit", keeper, receiptAction(2), 200);
        request(HttpMethod.POST, countPath + "/review", login("count-reviewer"), countReview(3, "APPROVE", null), 200);
        var all = request(HttpMethod.GET, "/warehouse/material-specs?keyword=" + code, press, null, 200);
        assertThat(all.at("/items/0/availableQuantity").asText()).isEqualTo("0.000");
        String specId = all.at("/items/0/specificationId").asText();
        String endpoint = "/warehouse/material-requests";
        var valid = materialRequestInput("冲压车间", specId, "7");
        assertThat(request(HttpMethod.POST, endpoint, press, valid, 201).at("/lines/0/pendingQuantity").asText()).isEqualTo("7.000");
        valid.put("purpose", "修改同一请求");
        assertThat(request(HttpMethod.POST, endpoint, press, valid, 409).path("code").asText()).isEqualTo("REQUEST_ID_CONFLICT");
        for (var quantity : List.of("0", "-1", "0.0001")) {
            request(HttpMethod.POST, endpoint, press, materialRequestInput("冲压车间", specId, quantity), 400);
        }
        var invalid = materialRequestInput("冲压车间", specId, "1");
        String failed = "无效明细-" + UUID.randomUUID();
        invalid.put("purpose", failed);
        invalid.put("lines", List.of(Map.of("specificationId", specId, "quantity", "1"),
                Map.of("specificationId", UUID.randomUUID(), "quantity", "1")));
        var rejected = request(HttpMethod.POST, endpoint, press, invalid, 400);
        assertThat(rejected.path("fields").has("lines[1].specificationId")).isTrue();
        assertThat(request(HttpMethod.GET, endpoint + "?keyword=" + failed, keeper, null, 200).path("total").asInt()).isZero();
    }

    @Test
    void warehouseMaterialRequestsCanSelectAnExactSpecificationBeyondTheFirstPage() {
        var press = login("press1");
        var keeper = login("keeper");
        String code = "VARIANT-" + UUID.randomUUID();
        var bin = warehouseLocation(keeper, "VARIANTS");
        var count = request(HttpMethod.POST, "/warehouse/counts", keeper, Map.of("locationId", bin.path("locationId").asText(),
                "requestId", UUID.randomUUID()), 201);
        String countPath = "/warehouse/counts/" + count.at("/count/countId").asText();
        var variants = java.util.stream.IntStream.rangeClosed(1, 22).mapToObj(grade ->
                Map.of("specification", Map.of("materialCode", code, "materialName", "同编码钢卷", "unit", "T", "grade", "G" + grade),
                        "actualQuantity", "1", "reason", "验收多个牌号")).toList();
        request(HttpMethod.PUT, countPath, keeper, Map.of("version", 1, "requestId", UUID.randomUUID(), "extraLines", variants), 200);
        request(HttpMethod.POST, countPath + "/submit", keeper, receiptAction(2), 200);
        request(HttpMethod.POST, countPath + "/review", login("count-reviewer"), countReview(3, "APPROVE", null), 200);
        var secondPage = request(HttpMethod.GET, "/warehouse/material-specs?keyword=" + code + "&page=2&size=20", press, null, 200);
        assertThat(secondPage.path("total").asInt()).isEqualTo(22);
        assertThat(secondPage.path("items").size()).isEqualTo(2);
        var specification = secondPage.at("/items/0");
        var uri = org.springframework.web.util.UriComponentsBuilder.fromUriString(client.getRootUri())
                .path("/api/v1/warehouse/stocks/summary").queryParam("specificationKey", "{key}")
                .encode().buildAndExpand(specification.path("specificationKey").asText()).toUri();
        var headers = new HttpHeaders();
        headers.setBearerAuth(press);
        var exact = client.exchange(uri, HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class);
        assertThat(exact.getStatusCode().value()).isEqualTo(200);
        assertThat(exact.getBody().path("total").asInt()).isOne();
        assertThat(exact.getBody().at("/items/0")).isEqualTo(specification);
        var input = materialRequestInput("冲压车间", specification.path("specificationId").asText(), "1");
        input.put("lines", List.of(Map.of("specificationId", specification.path("specificationId").asText(), "quantity", "1"),
                Map.of("specificationId", secondPage.at("/items/1/specificationId").asText(), "quantity", "1")));
        var result = request(HttpMethod.POST, "/warehouse/material-requests", press, input, 201);
        assertThat(result.path("lines").findValuesAsText("specificationId"))
                .containsExactly(specification.path("specificationId").asText(), secondPage.at("/items/1/specificationId").asText());
    }

    private JsonNode stockedRequestMaterial(String keeper, String code) {
        String buyer = login("buyer");
        var plan = request(HttpMethod.POST, "/purchase/plans", buyer, Map.of("department", "冲压车间", "purpose", "车间领料验收",
                "neededOn", "2027-01-18", "lines", List.of(Map.of("materialCode", code, "materialName", "领料验收钢卷", "unit", "T",
                        "quantity", "10"))), 201);
        String planPath = "/purchase/plans/" + plan.path("planId").asText();
        request(HttpMethod.POST, planPath + "/submit", buyer, receiptAction(1), 200);
        request(HttpMethod.POST, planPath + "/review", login("reviewer"),
                Map.of("version", 2, "requestId", UUID.randomUUID(), "decision", "APPROVE"), 200);
        var allocations = List.of(allocation(plan.at("/lines/0/planLineId").asText(), "10"));
        var contract = activateContract(buyer, contractDraft(buyer, contractSupplier(buyer), "10", allocations), 200);
        var receipt = submitReceiptDraft("/purchase/contracts/" + contract.path("contractId").asText(), login("receiver"),
                receiptInput(contract, "WH-MAT-" + UUID.randomUUID(), "10", "10", "0", allocations));
        var bin = warehouseLocation(keeper, "MATERIAL");
        request(HttpMethod.POST, warehouseInboundPath(keeper, receipt, bin, "10") + "/confirm", keeper, receiptAction(1), 200);
        return bin;
    }

    private static Map<String, Object> materialRequestInput(String department, String specificationId, String quantity) {
        return new java.util.HashMap<>(Map.of("department", department, "purpose", "下一班车间用料", "productionOrderNo", "MO-101",
                "requestId", UUID.randomUUID(), "lines", List.of(Map.of("specificationId", specificationId, "quantity", quantity))));
    }

    private Map<String, Object> warehouseTransferInput(String batchId, JsonNode from, JsonNode to, String quantity) {
        return new java.util.HashMap<>(Map.of("batchId", batchId, "fromLocationId", from.path("locationId").asText(),
                "toLocationId", to.path("locationId").asText(), "quantity", quantity, "requestId", UUID.randomUUID()));
    }

    private Map<String, String> countLine(JsonNode line) {
        return Map.of("countLineId", line.path("countLineId").asText(), "actualQuantity", line.path("bookQuantity").asText());
    }

    private JsonNode warehouseCountReceipt(String quantity) {
        var buyer = login("buyer");
        var plan = approvedContractPlan(buyer, login("reviewer"), quantity);
        String line = plan.at("/lines/0/planLineId").asText();
        var contract = activateContract(buyer, contractDraft(buyer, contractSupplier(buyer), quantity, List.of(allocation(line, quantity))), 200);
        return submitReceiptDraft("/purchase/contracts/" + contract.path("contractId").asText(), login("receiver"),
                receiptInput(contract, "WH-COUNT-" + UUID.randomUUID(), quantity, quantity, "0", List.of(allocation(line, quantity))));
    }

    private String warehouseInboundPath(String keeper, JsonNode receipt, JsonNode bin, String quantity) {
        var inbound = request(HttpMethod.POST, "/warehouse/inbounds", keeper, inboundDraft(receipt, bin, quantity), 201);
        return "/warehouse/inbounds/" + inbound.at("/inbound/inboundId").asText();
    }

    private JsonNode warehouseLocation(String keeper, String label) {
        return request(HttpMethod.POST, "/warehouse/locations", keeper, Map.of("requestId", UUID.randomUUID(),
                "code", label + "-" + UUID.randomUUID().toString().substring(0, 8), "name", label), 201);
    }

    private Map<String, Object> inboundDraft(JsonNode receipt, JsonNode location, String quantity) {
        return new java.util.HashMap<>(Map.of("receiptId", receipt.path("receiptId").asText(), "sourceVersion", receipt.path("version").asLong(),
                "requestId", UUID.randomUUID(), "lines", List.of(Map.of("contractLineId", receipt.at("/lines/0/contractLineId").asText(),
                        "locationId", location.path("locationId").asText(), "quantity", quantity))));
    }

    private Map<String, Object> closeAction(long version, String reason) {
        var action = new java.util.HashMap<>(receiptAction(version));
        if (reason != null) action.put("reason", reason);
        return action;
    }

    private JsonNode submitReceiptDraft(String contractPath, String receiver, Map<String, Object> input) {
        var draft = request(HttpMethod.POST, contractPath + "/receipts", receiver, input, 201);
        return request(HttpMethod.POST, "/purchase/receipts/" + draft.path("receiptId").asText() + "/submit", receiver,
                receiptAction(draft.path("version").asLong()), 200);
    }

    private Map<String, Object> receiptReturnInput(JsonNode contract, String delivery, String weighed, String accepted, String returned,
                                                  String reason, List<Map<String, String>> assigned, long version) {
        var line = new java.util.HashMap<String, Object>(Map.of("contractLineId", contract.at("/lines/0/contractLineId").asText(),
                "weighedQuantity", weighed, "acceptedQuantity", accepted, "returnedQuantity", returned, "allocations", assigned));
        if (reason != null) line.put("returnReason", reason);
        return Map.of("deliveryNo", delivery, "arrivedAt", "2027-01-18T14:05:00+08:00", "lines", List.of(line), "version", version);
    }

    private Map<String, Object> receiptInput(JsonNode contract, String delivery, String weighed, String accepted, String returned,
                                             List<Map<String, String>> assigned) {
        return new java.util.HashMap<>(Map.of("deliveryNo", delivery, "arrivedAt", "2027-01-18T14:05:00+08:00",
                "lines", List.of(Map.of("contractLineId", contract.at("/lines/0/contractLineId").asText(),
                        "weighedQuantity", weighed, "acceptedQuantity", accepted, "returnedQuantity", returned,
                        "acceptedCoilCount", 20, "allocations", assigned))));
    }

    private Map<String, Object> receiptAction(long version) {
        return Map.of("version", version, "requestId", UUID.randomUUID());
    }

    private Map<String, Object> receiptReview(JsonNode pending, String decision, String reason) {
        return Map.of("version", pending.path("version").asLong(), "contractVersion", pending.at("/pendingReview/contractVersion").asLong(),
                "requestId", UUID.randomUUID(), "decision", decision, "reason", reason);
    }

    private String contractSupplier(String buyer) {
        return request(HttpMethod.POST, "/purchase/suppliers", buyer, Map.of("code", "CONT-" + UUID.randomUUID().toString().substring(0,8),
                "name", "合同测试供应商", "type", "原材料"), 201).path("supplierId").asText();
    }

    private JsonNode approvedContractPlan(String buyer, String reviewer, String quantity) {
        String path = submittedPurchasePlan(buyer, quantity);
        return request(HttpMethod.POST, path + "/review", reviewer,
                Map.of("version", 2, "requestId", UUID.randomUUID(), "decision", "APPROVE"), 200);
    }

    private JsonNode readContractPlan(String buyer, JsonNode plan) {
        return request(HttpMethod.GET, "/purchase/plans/" + plan.path("planId").asText(), buyer, null, 200);
    }

    private Map<String, String> allocation(String planLineId, String quantity) {
        return Map.of("planLineId", planLineId, "quantity", quantity);
    }

    private Map<String, Object> contractInput(String supplier, String quantity, List<Map<String, String>> allocations) {
        return new java.util.HashMap<>(Map.of("number", "HT-" + UUID.randomUUID().toString().substring(0, 12),
                "supplierId", supplier, "signedOn", "2027-01-15",
                "lines", List.of(Map.of("quantity", quantity, "allocations", allocations))));
    }

    private JsonNode contractDraft(String buyer, String supplier, String quantity, List<Map<String, String>> allocations) {
        return request(HttpMethod.POST, "/purchase/contracts", buyer, contractInput(supplier, quantity, allocations), 201);
    }

    private String contractActivationPath(JsonNode draft) {
        return "/api/v1/purchase/contracts/" + draft.path("contractId").asText() + "/activate";
    }

    private JsonNode activateContract(String buyer, JsonNode draft, int expected) {
        return request(HttpMethod.POST, contractActivationPath(draft).substring("/api/v1".length()), buyer,
                Map.of("version", draft.path("version").asInt(), "requestId", UUID.randomUUID()), expected);
    }

    private String submittedPurchasePlan(String buyer, String quantity) {
        var draft = request(HttpMethod.POST, "/purchase/plans", buyer, purchasePlan("采购审核验收车间", quantity), 201);
        String path = "/purchase/plans/" + draft.path("planId").asText();
        request(HttpMethod.POST, path + "/submit", buyer, Map.of("version", 1, "requestId", UUID.randomUUID()), 200);
        return path;
    }

    private Map<String, Object> purchasePlan(String department, String quantity) {
        var body = new java.util.HashMap<String, Object>();
        body.put("department", department);
        body.put("purpose", "下一班补充原材料");
        body.put("neededOn", "2027-01-15");
        body.put("lines", List.of(Map.of("materialCode", "COIL-01", "materialName", "冷轧卷", "unit", "T", "quantity", quantity),
                Map.of("materialCode", "COIL-02", "materialName", "热轧卷", "unit", "T", "quantity", "3")));
        return body;
    }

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

    @Test
    void pendingHostHasNoAlerts() {
        var host = register(login("admin"), UUID.randomUUID().toString().substring(0, 12));
        var page = request(HttpMethod.GET, "/alerts?hostId=" + host.get("hostId").asText(), login("duty"), null, 200);
        assertThat(page.path("total").intValue()).isZero();
        assertThat(page.path("items").isArray()).isTrue();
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
