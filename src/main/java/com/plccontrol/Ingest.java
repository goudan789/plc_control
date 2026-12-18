package com.plccontrol;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Pattern;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.*;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1")
class Ingest {
    private final JdbcClient db;

    private final MonitorTime time;
    private final HostMonitoring monitoring;
    private final Sampling sampling;
    private final Access access;
    private final Pauses pauses;

    Ingest(JdbcClient db, MonitorTime time, HostMonitoring monitoring, Sampling sampling, Access access, Pauses pauses) {
        this.time = time;
        this.monitoring = monitoring;
        this.sampling = sampling;
        this.access = access;
        this.pauses = pauses;
        this.db = db;
    }

    record Startup(@NotNull UUID startupId, @NotNull Instant startedAt) {}
    record Opened(String sessionId, Instant serverTime, int heartbeatIntervalSeconds) {}
    enum SampleKind { LIVE, BACKFILL }
    record Progress(@Positive long sampleSeq, @NotNull Instant sampledAt, @NotNull SampleKind kind) {}
    record Pulse(@NotNull UUID sessionId, @Positive long seq, @NotNull Instant sentAt, @Valid Progress progress) {}
    record Receipt(Instant serverTime, String heartbeatResult, String progressResult) {}
    record Rotation(@NotNull @Pattern(regexp = "HOST|COLLECTOR") String subjectType, @NotNull UUID subjectId) {}
    record Rotated(String ingestToken) {}
    private record Session(String sessionId, String startupId, String startedAt, long lastSeq, String lastSentAt) {}

    private record Source(String id, String hostId, Signal kind) {}

    private Source lockSource(String header) {
        String hash = Access.bearerHash(header);
        var source = db.sql("SELECT id FROM host WHERE ingest_hash=?").param(hash).query(String.class)
                .optional().map(id -> new Source(id, id, Signal.HOST))
                .or(() -> db.sql("SELECT id,host_id FROM collector WHERE ingest_hash=?").param(hash)
                        .query((rs, row) -> new Source(rs.getString("id"), rs.getString("host_id"), Signal.COLLECTOR)).optional())
                .orElseThrow(ApiError::unauthorized);
        lockHost(source.hostId());
        // The lookup above only routes to the lock. A rotation may have committed while this request waited.
        if (db.sql("SELECT id FROM " + source.kind().table + " WHERE id=? AND ingest_hash=?")
                .params(source.id(), hash).query(String.class).optional().isEmpty()) {
            throw ApiError.unauthorized();
        }
        return source;
    }

    private void lockHost(String hostId) {
        db.sql("SELECT id FROM host WHERE id=? FOR UPDATE").param(hostId).query(String.class)
                .optional().orElseThrow(Ingest::subjectNotFound);
    }

    private static ApiError subjectNotFound() {
        return new ApiError(404, "NOT_FOUND", "未找到上报对象");
    }

    @PostMapping("/ingest-credentials/rotate")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    ResponseEntity<Rotated> rotate(@RequestHeader(value = "Authorization", required = false) String header,
                                  @RequestBody @Valid Rotation input) {
        if (!access.role(header).equals("ADMIN")) throw new ApiError(403, "FORBIDDEN", "仅管理员可轮换上报凭据");
        var kind = Signal.valueOf(input.subjectType());
        String id = input.subjectId().toString();
        String hostId = kind == Signal.HOST ? id : db.sql("SELECT host_id FROM collector WHERE id=?")
                .param(id).query(String.class).optional().orElseThrow(Ingest::subjectNotFound);
        lockHost(hostId);
        var source = new Source(id, hostId, kind);
        String token = Access.issueToken();
        int updated = db.sql("UPDATE " + kind.table + " SET ingest_hash=? WHERE id=?").params(Access.hash(token), id).update();
        if (updated == 0) throw subjectNotFound();
        retire(source, current(source));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Rotated(token));
    }

    private void retire(Source source, Session session) {
        if (session == null) return;
        var kind = source.kind();
        monitoring.resetRecovery(kind, source.id());
        db.sql("INSERT INTO retired_ingest_session(session_id,subject_type,subject_id,started_at) VALUES (?,?,?,?)")
                .params(session.sessionId(), kind.name(), source.id(), session.startedAt()).update();
        db.sql("INSERT INTO " + kind.replaced + "(" + kind.key + ", startup_id) VALUES (?, ?)")
                .params(source.id(), session.startupId()).update();
        db.sql("DELETE FROM " + kind.sessions + " WHERE " + kind.key + "=?").param(source.id()).update();
    }

    private Session current(Source source) {
        var kind = source.kind();
        return db.sql("SELECT session_id,startup_id,started_at,last_seq,last_sent_at FROM " + kind.sessions + " WHERE " + kind.key + "=?")
                .param(source.id()).query(Session.class).optional().orElse(null);
    }

    private Instant previousStartup(Source source, Session current) {
        if (current != null) return Instant.parse(current.startedAt());
        return db.sql("""
                SELECT started_at FROM retired_ingest_session WHERE subject_type=? AND subject_id=?
                ORDER BY id DESC LIMIT 1
                """).params(source.kind().name(), source.id()).query(String.class).optional().map(Instant::parse).orElse(null);
    }

    private boolean belongsElsewhere(String sessionId, Source source) {
        return db.sql("""
                SELECT 1 FROM (
                    SELECT 'HOST' AS subject_type,host_id AS subject_id FROM ingest_session WHERE session_id=:session
                    UNION ALL
                    SELECT 'COLLECTOR',collector_id FROM collector_session WHERE session_id=:session
                    UNION ALL
                    SELECT subject_type,subject_id FROM retired_ingest_session WHERE session_id=:session
                ) owner WHERE subject_type<>:kind OR subject_id<>:id LIMIT 1
                """).param("session",sessionId).param("kind", source.kind().name()).param("id",source.id())
                .query(Integer.class).optional().isPresent();
    }

    private void checkTime(Instant time, Instant now, int maxAge) {
        if (time.isBefore(now.minusSeconds(maxAge)) || time.isAfter(now.plusSeconds(5))) {
            throw new ApiError(422, "REPORT_TIME_OUT_OF_WINDOW", "请核对监控进程的系统时间");
        }
    }

    @PostMapping("/ingest/sessions")
    @Transactional(isolation = Isolation.READ_COMMITTED)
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
        Instant previous = previousStartup(source, current);
        if (previous != null && !request.startedAt().isAfter(previous)) {
            throw new ApiError(409, "STARTUP_STALE", "启动时间早于当前会话或与其相同");
        }
        String session = UUID.randomUUID().toString();
        retire(source, current);
        db.sql("INSERT INTO " + kind.sessions + "(" + kind.key + ", session_id, startup_id, started_at) VALUES (?, ?, ?, ?)")
                .params(id, session, startup, request.startedAt().toString()).update();
        return ResponseEntity.status(201).body(new Opened(session, now, 5));
    }

    @PostMapping("/ingest/heartbeats")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Receipt report(@RequestHeader(value = "Authorization", required = false) String header,
                   @RequestBody @Valid Pulse pulse) {
        Source source = lockSource(header);
        var kind = source.kind();
        String id = source.id();
        Session session = current(source);
        String sessionId = pulse.sessionId().toString();
        if (session == null || !session.sessionId().equals(sessionId)) {
            if (belongsElsewhere(sessionId, source)) {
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
        pauses.expire(source.hostId(), received);
        if (pauses.paused(source.hostId(), id)) {
            return recordReceipt(source, pulse, received, "OBSERVED_ONLY", pulse.progress() == null ? "NOT_EVALUATED" : "PAUSED");
        }
        var resume = pauses.window(kind, id);
        if (resume.isPresent() && MonitorTime.utc(pulse.sentAt()).isBefore(resume.get().resumedAt())) {
            return recordReceipt(source, pulse, received, "OBSERVED_ONLY");
        }
        if (kind == Signal.COLLECTOR && db.sql("SELECT COUNT(*) FROM collector WHERE id=? AND resume_since>?")
                .params(id,MonitorTime.utc(pulse.sentAt())).query(Integer.class).single() > 0)
            return recordReceipt(source, pulse, received, "OBSERVED_ONLY");
        boolean wasOnline = kind == Signal.COLLECTOR && resume.filter(Pauses.Resume::waiting).isEmpty() && sampling.online(id);
        if (resume.filter(Pauses.Resume::waiting).isPresent()) pauses.stopWaiting(kind, id);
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
