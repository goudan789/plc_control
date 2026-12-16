package com.plccontrol;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.*;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/ingest")
class Ingest {
    private final JdbcClient db;

    private final MonitorTime time;
    private final HostMonitoring monitoring;

    Ingest(JdbcClient db, MonitorTime time, HostMonitoring monitoring) {
        this.time = time;
        this.monitoring = monitoring;
        this.db = db;
    }

    record Startup(@NotNull UUID startupId, @NotNull Instant startedAt) {}
    record Opened(String sessionId, Instant serverTime, int heartbeatIntervalSeconds) {}
    record Pulse(@NotNull UUID sessionId, @Positive long seq, @NotNull Instant sentAt) {}
    record Receipt(Instant serverTime, String heartbeatResult, String progressResult) {}
    private record Session(String sessionId, String startupId, String startedAt, long lastSeq, String lastSentAt) {}

    private String lockHost(String header) {
        return db.sql("SELECT id FROM host WHERE ingest_hash = ? FOR UPDATE")
                .param(Access.bearerHash(header)).query(String.class).optional().orElseThrow(ApiError::unauthorized);
    }

    private Session current(String hostId) {
        return db.sql("SELECT session_id, startup_id, started_at, last_seq, last_sent_at FROM ingest_session WHERE host_id=?")
                .param(hostId).query(Session.class).optional().orElse(null);
    }



    private void checkTime(Instant time, Instant now, int maxAge) {
        if (time.isBefore(now.minusSeconds(maxAge)) || time.isAfter(now.plusSeconds(5))) {
            throw new ApiError(422, "REPORT_TIME_OUT_OF_WINDOW", "请核对监控进程的系统时间");
        }
    }

    @PostMapping("/sessions")
    @Transactional
    ResponseEntity<Opened> start(@RequestHeader(value = "Authorization", required = false) String header,
                                 @RequestBody @Valid Startup request) {
        String hostId = lockHost(header);
        Session current = current(hostId);
        Instant now = time.now();
        String startup = request.startupId().toString();
        if (current != null && current.startupId().equals(startup)) {
            if (!request.startedAt().equals(Instant.parse(current.startedAt()))) {
                throw new ApiError(409, "STARTUP_ID_REUSED", "启动标识对应的时间已改变");
            }
            return ResponseEntity.ok(new Opened(current.sessionId(), now, 5));
        }
        if (db.sql("SELECT 1 FROM replaced_startup WHERE host_id=? AND startup_id=?")
                .params(hostId, startup).query(Integer.class).optional().isPresent()) {
            throw new ApiError(409, "SESSION_REPLACED", "该启动会话已被替换");
        }
        checkTime(request.startedAt(), now, 30);
        if (current != null && !request.startedAt().isAfter(Instant.parse(current.startedAt()))) {
            throw new ApiError(409, "STARTUP_STALE", "启动时间早于当前会话或与其相同");
        }
        String session = UUID.randomUUID().toString();
        if (current != null) {
            monitoring.resetRecovery(hostId);
            db.sql("INSERT INTO replaced_startup(host_id, startup_id) VALUES (?, ?)")
                    .params(hostId, current.startupId()).update();
            db.sql("DELETE FROM ingest_session WHERE host_id=?").param(hostId).update();
        }
        db.sql("INSERT INTO ingest_session(host_id, session_id, startup_id, started_at) VALUES (?, ?, ?, ?)")
                .params(hostId, session, startup, request.startedAt().toString()).update();
        return ResponseEntity.status(201).body(new Opened(session, now, 5));
    }

    @PostMapping("/heartbeats")
    @Transactional
    Receipt report(@RequestHeader(value = "Authorization", required = false) String header,
                   @RequestBody @Valid Pulse pulse) {
        String hostId = lockHost(header);
        Session session = current(hostId);
        String sessionId = pulse.sessionId().toString();
        if (session == null || !session.sessionId().equals(sessionId)) {
            if (db.sql("SELECT host_id FROM ingest_session WHERE session_id=?").param(sessionId)
                    .query(String.class).optional().isPresent()) {
                throw new ApiError(403, "FORBIDDEN", "凭据与上报对象不匹配");
            }
            throw new ApiError(409, "SESSION_REPLACED", "会话已失效");
        }
        Instant received = time.now();
        if (pulse.seq() < session.lastSeq()) return recordReceipt(hostId, pulse, received, "STALE");
        if (pulse.seq() == session.lastSeq()) {
            if (!pulse.sentAt().toString().equals(session.lastSentAt())) {
                throw new ApiError(409, "SEQUENCE_REUSED", "心跳序号已用于其他报文");
            }
            return recordReceipt(hostId, pulse, received, "DUPLICATE");
        }
        checkTime(pulse.sentAt(), received, 10);
        db.sql("UPDATE ingest_session SET last_seq=?, last_sent_at=? WHERE host_id=?")
                .params(pulse.seq(), pulse.sentAt().toString(), hostId).update();
        if (!monitoring.accept(hostId, pulse, received)) return recordReceipt(hostId, pulse, received, "OBSERVED_ONLY");
        db.sql("UPDATE host SET last_heartbeat=? WHERE id=?")
                .params(LocalDateTime.ofInstant(received, ZoneOffset.UTC), hostId).update();
        return recordReceipt(hostId, pulse, received, "ACCEPTED");
    }

    private Receipt recordReceipt(String hostId, Pulse pulse, Instant received, String result) {
        db.sql("INSERT INTO heartbeat_receipt(host_id, session_id, seq, received_at, result) VALUES (?, ?, ?, ?, ?)")
                .params(hostId, pulse.sessionId().toString(), pulse.seq(),
                        LocalDateTime.ofInstant(received, ZoneOffset.UTC), result).update();
        return new Receipt(received, result, "ACCEPTED".equals(result) ? "NO_PROGRESS" : "NOT_EVALUATED");
    }
}
