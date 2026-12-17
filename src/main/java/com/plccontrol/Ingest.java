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
    private final Sampling sampling;

    Ingest(JdbcClient db, MonitorTime time, HostMonitoring monitoring, Sampling sampling) {
        this.time = time;
        this.monitoring = monitoring;
        this.sampling = sampling;
        this.db = db;
    }

    record Startup(@NotNull UUID startupId, @NotNull Instant startedAt) {}
    record Opened(String sessionId, Instant serverTime, int heartbeatIntervalSeconds) {}
    enum SampleKind { LIVE, BACKFILL }
    record Progress(@Positive long sampleSeq, @NotNull Instant sampledAt, @NotNull SampleKind kind) {}
    record Pulse(@NotNull UUID sessionId, @Positive long seq, @NotNull Instant sentAt, @Valid Progress progress) {}
    record Receipt(Instant serverTime, String heartbeatResult, String progressResult) {}
    private record Session(String sessionId, String startupId, String startedAt, long lastSeq, String lastSentAt) {}

    private record Source(String id, String hostId, Signal kind) {}

    private Source lockSource(String header) {
        String hash = Access.bearerHash(header);
        var host = db.sql("SELECT id FROM host WHERE ingest_hash=? FOR UPDATE").param(hash).query(String.class).optional();
        if (host.isPresent()) return new Source(host.get(), host.get(), Signal.HOST);
        var source = db.sql("SELECT id,host_id FROM collector WHERE ingest_hash=?").param(hash)
                .query((rs,row) -> new Source(rs.getString("id"),rs.getString("host_id"),Signal.COLLECTOR))
                .optional().orElseThrow(ApiError::unauthorized);
        db.sql("SELECT id FROM host WHERE id=? FOR UPDATE").param(source.hostId()).query(String.class).single();
        return source;
    }

    private Session current(Source source) {
        var kind = source.kind();
        return db.sql("SELECT session_id,startup_id,started_at,last_seq,last_sent_at FROM " + kind.sessions + " WHERE " + kind.key + "=?")
                .param(source.id()).query(Session.class).optional().orElse(null);
    }

    private void checkTime(Instant time, Instant now, int maxAge) {
        if (time.isBefore(now.minusSeconds(maxAge)) || time.isAfter(now.plusSeconds(5))) {
            throw new ApiError(422, "REPORT_TIME_OUT_OF_WINDOW", "请核对监控进程的系统时间");
        }
    }

    @PostMapping("/sessions")
    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    ResponseEntity<Opened> start(@RequestHeader(value = "Authorization", required = false) String header,
                                 @RequestBody @Valid Startup request) {
        Source source = lockSource(header);
        var kind = source.kind();
        String id = source.id();
        Session current = current(source);
        Instant now = time.now();
        String startup = request.startupId().toString();
        if (current != null && current.startupId().equals(startup)) {
            if (!request.startedAt().equals(Instant.parse(current.startedAt()))) {
                throw new ApiError(409, "STARTUP_ID_REUSED", "启动标识对应的时间已改变");
            }
            return ResponseEntity.ok(new Opened(current.sessionId(), now, 5));
        }
        if (db.sql("SELECT 1 FROM " + kind.replaced + " WHERE " + kind.key + "=? AND startup_id=?")
                .params(id, startup).query(Integer.class).optional().isPresent()) {
            throw new ApiError(409, "SESSION_REPLACED", "该启动会话已被替换");
        }
        checkTime(request.startedAt(), now, 30);
        if (current != null && !request.startedAt().isAfter(Instant.parse(current.startedAt()))) {
            throw new ApiError(409, "STARTUP_STALE", "启动时间早于当前会话或与其相同");
        }
        String session = UUID.randomUUID().toString();
        if (current != null) {
            monitoring.resetRecovery(kind,id);
            db.sql("INSERT INTO " + kind.replaced + "(" + kind.key + ", startup_id) VALUES (?, ?)")
                    .params(id, current.startupId()).update();
            db.sql("DELETE FROM " + kind.sessions + " WHERE " + kind.key + "=?").param(id).update();
        }
        db.sql("INSERT INTO " + kind.sessions + "(" + kind.key + ", session_id, startup_id, started_at) VALUES (?, ?, ?, ?)")
                .params(id, session, startup, request.startedAt().toString()).update();
        return ResponseEntity.status(201).body(new Opened(session, now, 5));
    }

    @PostMapping("/heartbeats")
    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    Receipt report(@RequestHeader(value = "Authorization", required = false) String header,
                   @RequestBody @Valid Pulse pulse) {
        Source source = lockSource(header);
        var kind = source.kind();
        String id = source.id();
        Session session = current(source);
        String sessionId = pulse.sessionId().toString();
        if (session == null || !session.sessionId().equals(sessionId)) {
            if (db.sql("SELECT session_id FROM ingest_session WHERE session_id=:session UNION ALL SELECT session_id FROM collector_session WHERE session_id=:session").param("session", sessionId)
                    .query(String.class).optional().isPresent()) {
                throw new ApiError(403, "FORBIDDEN", "凭据与上报对象不匹配");
            }
            throw new ApiError(409, "SESSION_REPLACED", "会话已失效");
        }
        if (kind == Signal.HOST && pulse.progress() != null) throw ApiError.field("progress", "只有采集程序可以上报采样进度");
        Instant received = time.now();
        if (pulse.seq() < session.lastSeq()) return recordReceipt(source, pulse, received, "STALE");
        if (pulse.seq() == session.lastSeq()) {
            if (!pulse.sentAt().toString().equals(session.lastSentAt())
                    || (kind == Signal.COLLECTOR && !sampling.sameProgress(pulse))) {
                throw new ApiError(409, "SEQUENCE_REUSED", "心跳序号已用于其他报文");
            }
            return recordReceipt(source, pulse, received, "DUPLICATE");
        }
        checkTime(pulse.sentAt(), received, 10);
        db.sql("UPDATE " + kind.sessions + " SET last_seq=?, last_sent_at=? WHERE " + kind.key + "=?")
                .params(pulse.seq(), pulse.sentAt().toString(), id).update();
        if (kind == Signal.COLLECTOR && db.sql("SELECT COUNT(*) FROM collector WHERE id=? AND resume_since>?")
                .params(id,MonitorTime.utc(pulse.sentAt())).query(Integer.class).single() > 0)
            return recordReceipt(source, pulse, received, "OBSERVED_ONLY");
        boolean wasOnline = kind == Signal.COLLECTOR && sampling.online(id);
        monitoring.observeRecovery(kind,id, pulse.sessionId(), received);
        String reset = kind == Signal.COLLECTOR ? ",unconfirmed=FALSE" : "";
        db.sql("UPDATE " + kind.table + " SET last_heartbeat=?" + reset + " WHERE id=?")
                .params(LocalDateTime.ofInstant(received, ZoneOffset.UTC), id).update();
        String progressResult = kind == Signal.COLLECTOR ? sampling.accept(id, pulse, received, wasOnline) : "NO_PROGRESS";
        return recordReceipt(source, pulse, received, "ACCEPTED", progressResult);
    }

    private Receipt recordReceipt(Source source, Pulse pulse, Instant received, String result) {
        return recordReceipt(source, pulse, received, result, "NOT_EVALUATED");
    }

    private Receipt recordReceipt(Source source, Pulse pulse, Instant received, String result, String progressResult) {
        var kind = source.kind();
        db.sql("INSERT INTO " + kind.receipts + "(" + kind.key + ", session_id, seq, received_at, result) VALUES (?, ?, ?, ?, ?)")
                .params(source.id(), pulse.sessionId().toString(), pulse.seq(),
                        LocalDateTime.ofInstant(received, ZoneOffset.UTC), result).update();
        if (kind == Signal.COLLECTOR) {
            sampling.receipt(source.id(), pulse, received, progressResult,
                    "ACCEPTED".equals(result) || "OBSERVED_ONLY".equals(result));
        }
        return new Receipt(received, result, progressResult);
    }
}
