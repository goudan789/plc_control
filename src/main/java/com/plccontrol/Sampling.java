package com.plccontrol;

import java.time.*;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
class Sampling {
    static final String ALERT_TYPE = "DATA_STALE";
    static final Duration STALE_AFTER = Duration.ofSeconds(30);
    private final JdbcClient db;

    Sampling(JdbcClient db) {
        this.db = db;
    }

    private record Position(LocalDateTime onlineSince, LocalDateTime resumeAt,
                            String sampleSession, Long sampleSeq, LocalDateTime sampledAt, LocalDateTime receivedAt) {}

    private java.util.Optional<Position> position(String collector) {
        return db.sql("SELECT online_since,resume_at,sample_session,sample_seq,sampled_at,received_at FROM collector_sampling WHERE collector_id=?")
                .param(collector).query(Position.class).optional();
    }

    boolean online(String collector) {
        return db.sql("""
                SELECT c.last_heartbeat IS NOT NULL AND NOT c.unconfirmed
                    AND (c.resume_since IS NULL OR c.resume_since <= c.last_heartbeat)
                    AND a.id IS NULL
                FROM collector c LEFT JOIN collector_alert a ON a.active_collector=c.id
                WHERE c.id=?
                """).param(collector).query(Boolean.class).single();
    }

    void openRecoveryWindows(String host, LocalDateTime now) {
        db.sql("""
                UPDATE collector_sampling s JOIN collector c ON c.id=s.collector_id
                SET s.resume_at=? WHERE c.host_id=? AND c.unconfirmed AND NOT EXISTS
                (SELECT 1 FROM monitoring_pause p WHERE p.subject_type='COLLECTOR' AND p.active_subject=c.id)
                """).params(now, host).update();
    }

    String accept(String collector, Ingest.Pulse pulse, Instant received, boolean wasOnline) {
        var now = MonitorTime.utc(received);
        boolean online = online(collector);
        if (!wasOnline && online) {
            db.sql("""
                    INSERT INTO collector_sampling(collector_id,online_since,resume_at)
                    VALUES(?,?,(SELECT resumed_at FROM monitoring_resume WHERE subject_type='COLLECTOR' AND subject_id=?))
                    ON DUPLICATE KEY UPDATE online_since=?
                    """).params(collector, now, collector, now).update();
        }
        var position = position(collector).orElseThrow();
        var progress = pulse.progress();
        String result = classify(progress, pulse, position, received);
        if ("ADVANCED".equals(result)) {
            db.sql("UPDATE collector_sampling SET sample_session=?,sample_seq=?,sampled_at=?,received_at=? WHERE collector_id=?")
                    .params(pulse.sessionId().toString(), progress.sampleSeq(), MonitorTime.utc(progress.sampledAt()), now, collector).update();
        }
        if (online && (!wasOnline || "ADVANCED".equals(result))) recover(collector, now);
        return result;
    }

    private String classify(Ingest.Progress progress, Ingest.Pulse pulse, Position position, Instant received) {
        if (progress == null) return "NO_PROGRESS";
        if (progress.kind() == Ingest.SampleKind.BACKFILL) return "BACKFILL";
        Instant stamp = progress.sampledAt();
        var sampled = MonitorTime.utc(stamp);
        if (stamp.isBefore(received.minusSeconds(10)) || stamp.isAfter(received.plusSeconds(5))
                || stamp.isAfter(pulse.sentAt())
                || (position.resumeAt() != null && sampled.isBefore(position.resumeAt()))
                || (position.sampledAt() != null && !sampled.isAfter(position.sampledAt()))
                || (pulse.sessionId().toString().equals(position.sampleSession()) && progress.sampleSeq() <= position.sampleSeq())) {
            return "STALE";
        }
        return "ADVANCED";
    }

    private void recover(String collector, LocalDateTime now) {
        db.sql("""
                UPDATE data_stale_alert a JOIN collector_sampling s ON s.collector_id=a.collector_id
                SET a.recovered_at=?,a.recovery_sample_seq=s.sample_seq,a.recovery_sampled_at=s.sampled_at,
                    a.recovery_received_at=s.received_at,a.recovery_session=s.sample_session
                WHERE a.active_collector=? AND s.sampled_at>a.detected_at
                  AND (s.resume_at IS NULL OR (s.sampled_at>s.resume_at AND s.received_at>=s.resume_at))
                  AND s.received_at>?
                """).params(now, collector, now.minus(STALE_AFTER)).update();
    }

    void detect(String collector, Instant now) {
        var received = MonitorTime.utc(now);
        db.sql("""
                INSERT INTO data_stale_alert(id,collector_id,detected_at,baseline_at,last_sampled_at,last_received_at)
                SELECT ?,s.collector_id,?,
                       GREATEST(s.online_since,COALESCE(s.received_at,s.online_since),COALESCE(s.resume_at,s.online_since)),
                       s.sampled_at,s.received_at
                FROM collector_sampling s LEFT JOIN data_stale_alert a ON a.active_collector=s.collector_id
                WHERE s.collector_id=? AND a.id IS NULL
                  AND GREATEST(s.online_since,COALESCE(s.received_at,s.online_since),COALESCE(s.resume_at,s.online_since))<=?
                """).params(UUID.randomUUID().toString(), received, collector, received.minus(STALE_AFTER)).update();
    }

    boolean sameProgress(Ingest.Pulse pulse) {
        var entries = db.sql("""
                SELECT sample_seq,sampled_at,sample_kind FROM sample_receipt
                WHERE session_id=? AND heartbeat_seq=? AND new_packet
                """).params(pulse.sessionId().toString(), pulse.seq()).query((rs, index) ->
                new Ingest.Progress(rs.getLong("sample_seq"), Instant.parse(rs.getString("sampled_at")),
                        Ingest.SampleKind.valueOf(rs.getString("sample_kind")))).optional();
        return java.util.Objects.equals(entries.orElse(null), pulse.progress());
    }

    void receipt(String collector, Ingest.Pulse pulse, Instant received, String result, boolean newPacket) {
        var progress = pulse.progress();
        if (progress == null) return;
        db.sql("""
                INSERT INTO sample_receipt(collector_id,session_id,heartbeat_seq,sample_seq,sampled_at,sample_kind,received_at,result,new_packet)
                VALUES(?,?,?,?,?,?,?,?,?)
                """).params(collector, pulse.sessionId().toString(), pulse.seq(), progress.sampleSeq(),
                progress.sampledAt().toString(), progress.kind().name(), MonitorTime.utc(received), result, newPacket).update();
    }
}
