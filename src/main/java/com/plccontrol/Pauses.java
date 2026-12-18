package com.plccontrol;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;

@RestController
@RequestMapping("/api/v1/monitoring-pauses")
class Pauses {
    private static final Instant MAX_END = Instant.parse("9999-12-31T23:59:59.999999Z");
    private static final String ACTIVE = "actual_ended_at IS NULL";
    private static final RowMapper<Pause> ROW = (rs, row) -> new Pause(
            rs.getString("id"), rs.getString("host_id"), rs.getString("subject_type"), rs.getString("subject_id"),
            rs.getString("actor_id"), rs.getString("reason"), HostAlert.timestamp(rs, "started_at"),
            HostAlert.timestamp(rs, "ends_at"), HostAlert.timestamp(rs, "actual_ended_at"),
            rs.getString("ended_by"), rs.getString("end_reason"));

    private final JdbcClient db;
    private final Access access;
    private final MonitorTime time;

    Pauses(JdbcClient db, Access access, MonitorTime time) {
        this.db = db;
        this.access = access;
        this.time = time;
    }

    record Create(@NotNull @Pattern(regexp = "HOST|COLLECTOR") String subjectType,
                  @NotNull UUID subjectId, @NotBlank @Size(max = 200) String reason,
                  @NotNull Instant endsAt, @NotNull UUID requestId) {
        Create {
            if (reason != null) reason = reason.strip();
            if (endsAt != null) endsAt = endsAt.truncatedTo(ChronoUnit.MICROS);
        }
    }

    record End(@Size(max = 200) String reason) {
        End {
            if (reason != null) {
                reason = reason.strip();
                if (reason.isEmpty()) reason = null;
            }
        }
    }

    record Pause(String pauseId, String hostId, String subjectType, String subjectId, String actorId, String reason,
                 Instant startedAt, Instant endsAt, Instant actualEndedAt, String endedBy, String endReason) {
        @com.fasterxml.jackson.annotation.JsonProperty("status")
        public String status() { return actualEndedAt == null ? "ACTIVE" : "ENDED"; }
    }

    record Resume(LocalDateTime resumedAt, boolean waiting) {}

    private String duty(String header) {
        var user = access.principal(header);
        if (!"DUTY".equals(user.userRole())) throw new ApiError(403, "FORBIDDEN", "仅值班员可操作监控暂停");
        return user.userId();
    }

    private void lockHost(String id) {
        db.sql("SELECT id FROM host WHERE id=? FOR UPDATE").param(id).query(String.class).optional()
                .orElseThrow(() -> new ApiError(404, "NOT_FOUND", "未找到工控机"));
    }

    @PostMapping
    @Transactional(isolation = Isolation.READ_COMMITTED)
    ResponseEntity<Pause> create(@RequestHeader(value = "Authorization", required = false) String header,
                                 @Valid @RequestBody Create input) {
        String actor = duty(header);
        byRequest(actor, input.requestId()).ifPresent(previous -> checkReplay(previous, input));
        String kind = input.subjectType();
        String id = input.subjectId().toString();
        String host = kind.equals("HOST") ? id : db.sql("SELECT host_id FROM collector WHERE id=?")
                .param(id).query(String.class).optional().orElseThrow(() -> new ApiError(404, "NOT_FOUND", "未找到采集程序"));
        lockHost(host);
        Instant now = time.now();
        expire(host, now);
        var previous = byRequest(actor, input.requestId());
        if (previous.isPresent()) return replay(previous.get(), input);
        if (!input.endsAt().isAfter(now)) throw ApiError.field("endsAt", "预计结束时间须晚于当前时间");
        if (input.endsAt().isAfter(MAX_END)) throw ApiError.field("endsAt", "预计结束时间超出支持范围");

        establishedPause(kind, id).ifPresent(existing -> {
            throw new ApiError(409, "PAUSE_EXISTS", "该对象已有直接生效的暂停").with("pauseId", existing);
        });
        String pauseId = UUID.randomUUID().toString();
        try {
            db.sql("""
                    INSERT INTO monitoring_pause(id,host_id,subject_type,subject_id,actor_id,request_id,reason,started_at,ends_at)
                    VALUES (?,?,?,?,?,?,?,?,?)
                    """).params(pauseId, host, kind, id, actor, input.requestId().toString(), input.reason(),
                    MonitorTime.utc(now), MonitorTime.utc(input.endsAt())).update();
        } catch (DuplicateKeyException conflict) {
            // A concurrent retry for this actor may have targeted another owning host.
            var saved = byRequest(actor, input.requestId());
            if (saved.isPresent()) return replay(saved.get(), input);
            throw conflict;
        }
        return ResponseEntity.status(201).body(find(pauseId));
    }

    private Optional<Pause> byRequest(String actor, UUID id) {
        return db.sql("SELECT * FROM monitoring_pause WHERE actor_id=? AND request_id=?")
                .params(actor, id.toString()).query(ROW).optional();
    }

    private ResponseEntity<Pause> replay(Pause old, Create input) {
        checkReplay(old, input);
        return ResponseEntity.ok(old);
    }

    private void checkReplay(Pause old, Create input) {
        if (!old.subjectType().equals(input.subjectType()) || !old.subjectId().equals(input.subjectId().toString())
                || !old.reason().equals(input.reason()) || !old.endsAt().equals(input.endsAt())) {
            throw new ApiError(409, "IDEMPOTENCY_KEY_REUSED", "请求编号已用于其他暂停内容").with("pauseId", old.pauseId());
        }
    }

    @PostMapping("/{pauseId}/end")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Pause end(@RequestHeader(value = "Authorization", required = false) String header,
              @PathVariable UUID pauseId, @Valid @RequestBody(required = false) End input) {
        String actor = duty(header);
        String id = pauseId.toString();
        String host = find(id).hostId();
        lockHost(host);
        Instant now = time.now();
        expire(host, now);
        var pause = find(id);
        if (pause.actualEndedAt() == null) {
            finish(pause, now, actor, input == null ? null : input.reason());
            return find(id);
        }
        return pause;
    }

    private Pause find(String id) {
        return db.sql("SELECT * FROM monitoring_pause WHERE id=?").param(id).query(ROW).optional()
                .orElseThrow(() -> new ApiError(404, "NOT_FOUND", "未找到暂停记录"));
    }

    List<Pause> history(String host) {
        return db.sql("SELECT * FROM monitoring_pause WHERE host_id=? ORDER BY started_at DESC,id DESC")
                .param(host).query(ROW).list();
    }

    List<Pause> duringAlert(String host, String subject, Instant detectedAt, Instant recoveredAt) {
        return db.sql("""
                SELECT * FROM monitoring_pause WHERE host_id=?
                  AND (subject_type='HOST' OR subject_id=?)
                  AND started_at<=? AND (actual_ended_at IS NULL OR actual_ended_at>?)
                ORDER BY started_at,id
                """).params(host, subject, MonitorTime.utc(recoveredAt == null ? time.now() : recoveredAt),
                MonitorTime.utc(detectedAt)).query(ROW).list();
    }

    private Optional<String> establishedPause(String kind, String id) {
        return db.sql("SELECT id FROM monitoring_pause WHERE subject_type=? AND active_subject=?")
                .params(kind, id).query(String.class).optional();
    }

    // Called under the owning host lock, also by the scanner and before ingest applies any evidence.
    void expire(String host, Instant now) {
        db.sql("SELECT * FROM monitoring_pause WHERE host_id=? AND " + ACTIVE + " AND ends_at<=? ORDER BY ends_at,id")
                .params(host, MonitorTime.utc(now)).query(ROW).list()
                .forEach(pause -> finish(pause, pause.endsAt(), null, null));
    }

    boolean paused(String host, String subject) {
        return db.sql("""
                SELECT id FROM monitoring_pause WHERE host_id=? AND actual_ended_at IS NULL
                  AND (subject_type='HOST' OR subject_id=?) LIMIT 1
                """).params(host, subject).query(String.class).optional().isPresent();
    }

    private void finish(Pause pause, Instant end, String actor, String reason) {
        db.sql("UPDATE monitoring_pause SET actual_ended_at=?,ended_by=?,end_reason=? WHERE id=?")
                .param(1, MonitorTime.utc(end)).param(2, actor).param(3, reason).param(4, pause.pauseId()).update();
        String host = pause.hostId();
        if ("HOST".equals(pause.subjectType())) {
            resume(host, Signal.HOST, host, end);
            db.sql("SELECT id FROM collector WHERE host_id=? ORDER BY id").param(host).query(String.class).list()
                    .forEach(id -> resume(host, Signal.COLLECTOR, id, end));
        } else {
            resume(host, Signal.COLLECTOR, pause.subjectId(), end);
        }
    }

    private void resume(String host, Signal kind, String id, Instant end) {
        if (paused(host, id)) return;
        var stamp = MonitorTime.utc(end);
        boolean waiting = db.sql("SELECT last_heartbeat IS NOT NULL FROM " + kind.table + " WHERE id=?")
                .param(id).query(Boolean.class).single();
        db.sql("""
                INSERT INTO monitoring_resume(host_id,subject_type,subject_id,resumed_at,waiting) VALUES(?,?,?,?,?)
                ON DUPLICATE KEY UPDATE resumed_at=?,waiting=?
                """).params(host, kind.name(), id, stamp, waiting, stamp, waiting).update();
        kind.resetRecovery(db, id);
        if (kind == Signal.COLLECTOR) {
            db.sql("UPDATE collector SET unconfirmed=FALSE,resume_since=NULL WHERE id=?").param(id).update();
            db.sql("UPDATE collector_sampling SET resume_at=? WHERE collector_id=?").params(stamp, id).update();
        }
    }

    Optional<Resume> window(Signal kind, String id) {
        return db.sql("SELECT resumed_at,waiting FROM monitoring_resume WHERE subject_type=? AND subject_id=?")
                .params(kind.name(), id).query(Resume.class).optional();
    }

    void stopWaiting(Signal kind, String id) {
        db.sql("UPDATE monitoring_resume SET waiting=FALSE WHERE subject_type=? AND subject_id=? AND waiting")
                .params(kind.name(), id).update();
    }
}
