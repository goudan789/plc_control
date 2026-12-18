package com.plccontrol;

import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Service
class HostMonitoring {
    private static final Duration OFFLINE_AFTER = Duration.ofSeconds(20);
    private static final Duration MIN_RECOVERY_INTERVAL = Duration.ofSeconds(3);
    private static final Duration MAX_RECOVERY_INTERVAL = Duration.ofSeconds(10);
    private final JdbcClient db;
    private final MonitorTime time;
    private final TransactionTemplate transactions;
    private final Sampling sampling;
    private final Pauses pauses;

    HostMonitoring(JdbcClient db, MonitorTime time, TransactionTemplate transactions, Sampling sampling, Pauses pauses) {
        this.db = db;
        this.time = time;
        this.transactions = transactions;
        this.sampling = sampling;
        this.pauses = pauses;
    }

    // Ingestion and scanning both serialize on host.id before reading signal or alert state.
    void scan() {
        Instant snapshot = time.now();
        var ids = db.sql("""
                SELECT h.id FROM host h LEFT JOIN host_alert a ON a.active_host=h.id
                WHERE (a.id IS NULL AND h.last_heartbeat <= :offline)
                   OR (a.first_at IS NOT NULL AND COALESCE(a.second_at,a.first_at) < :expired)
                   OR EXISTS (SELECT 1 FROM collector c LEFT JOIN collector_alert ca ON ca.active_collector=c.id
                              WHERE c.host_id=h.id AND (
                                 (c.last_heartbeat<=:offline AND c.unconfirmed=FALSE AND (c.resume_since IS NULL OR c.resume_since<=:offline)
                                  AND (ca.id IS NULL OR a.id IS NOT NULL OR c.resume_since>c.last_heartbeat))
                                 OR COALESCE(ca.second_at,ca.first_at) < :expired))
                   OR EXISTS (SELECT 1 FROM collector c JOIN collector_sampling s ON s.collector_id=c.id
                              LEFT JOIN collector_alert ca ON ca.active_collector=c.id
                              LEFT JOIN data_stale_alert da ON da.active_collector=c.id
                              WHERE c.host_id=h.id AND c.last_heartbeat>:offline AND NOT c.unconfirmed
                                AND ca.id IS NULL AND da.id IS NULL
                                AND (c.resume_since IS NULL OR c.resume_since<=c.last_heartbeat)
                                AND GREATEST(s.online_since,COALESCE(s.received_at,s.online_since),
                                             COALESCE(s.resume_at,s.online_since))<=:stale)
                   OR EXISTS (SELECT 1 FROM monitoring_pause p WHERE p.host_id=h.id AND p.actual_ended_at IS NULL AND p.ends_at<=:now)
                   OR EXISTS (SELECT 1 FROM monitoring_resume r WHERE r.host_id=h.id AND r.waiting AND r.resumed_at<=:offline)
                ORDER BY h.id
                """).param("offline", MonitorTime.utc(snapshot.minus(OFFLINE_AFTER)))
                .param("now", MonitorTime.utc(snapshot))
                .param("expired", MonitorTime.utc(snapshot.minus(MAX_RECOVERY_INTERVAL)))
                .param("stale", MonitorTime.utc(snapshot.minus(Sampling.STALE_AFTER))).query(String.class).list();
        for (var id : ids) {
            transactions.executeWithoutResult(status -> {
                var locked = db.sql("SELECT id FROM host WHERE id=? FOR UPDATE SKIP LOCKED").param(id).query(String.class).optional();
                if (locked.isEmpty()) return;
                Instant now = time.now();
                pauses.expire(id, now);
                if (pauses.paused(id, id)) return;
                boolean waiting = waiting(Signal.HOST, id, now);
                if (!waiting) {
                    db.sql("SELECT last_heartbeat FROM host WHERE id=?").param(id).query(LocalDateTime.class).optional()
                            .ifPresent(last -> detect(Signal.HOST, id, last.toInstant(ZoneOffset.UTC), now));
                }
                scanCollectors(id, now, waiting || activeAlert(Signal.HOST, id).isPresent());
            });
        }
    }

    private boolean waiting(Signal kind, String id, Instant now) {
        var resume = pauses.window(kind, id).filter(Pauses.Resume::waiting);
        if (resume.isEmpty()) return false;
        if (MonitorTime.utc(now).isBefore(resume.get().resumedAt().plus(OFFLINE_AFTER))) return true;
        pauses.stopWaiting(kind, id);
        return false;
    }

    private void scanCollectors(String host, Instant now, boolean blocked) {
        var cutoff = MonitorTime.utc(now.minus(OFFLINE_AFTER));
        var children = db.sql("SELECT id,last_heartbeat,resume_since FROM collector WHERE host_id=? AND last_heartbeat IS NOT NULL ORDER BY id")
                .param(host).query((rs,n) -> new CollectorTimes(rs.getString("id"),
                        rs.getObject("last_heartbeat",LocalDateTime.class),rs.getObject("resume_since",LocalDateTime.class))).list();
        for (var row : children) {
            String id = row.id();
            if (pauses.paused(host, id) || waiting(Signal.COLLECTOR, id, now)) continue;
            if (blocked && !row.last().isAfter(cutoff)) {
                db.sql("UPDATE collector SET unconfirmed=TRUE,resume_since=NULL WHERE id=?").param(id).update();
                resetRecovery(Signal.COLLECTOR,id);
            } else if (!row.waitingForReport() || !row.resume().isAfter(cutoff)) {
                detect(Signal.COLLECTOR,id,row.last().toInstant(ZoneOffset.UTC),now);
                if (row.waitingForReport())
                    db.sql("UPDATE collector SET resume_since=NULL WHERE id=?").param(id).update();
            }
            if (row.last().isAfter(cutoff) && sampling.online(id)) sampling.detect(id, now);
        }
    }

    private record CollectorTimes(String id, LocalDateTime last, LocalDateTime resume) {
        boolean waitingForReport() { return resume != null && resume.isAfter(last); }
    }

    private Optional<HostAlert> activeAlert(Signal kind,String id) {
        return db.sql("SELECT *, " + kind.key + " AS subject_id FROM " + kind.alerts + " WHERE " + kind.active + "=? AND alert_type=?")
                .params(id,kind.type).query(HostAlert.ROW).optional();
    }

    private boolean expired(Instant previous, Instant now) {
        return previous != null && now.isAfter(previous.plus(MAX_RECOVERY_INTERVAL));
    }

    private void detect(Signal kind, String subject, Instant last, Instant now) {
        var active = activeAlert(kind, subject);
        if (active.isPresent()) {
            if (expired(active.get().lastCounted(), now)) resetRecovery(kind,subject);
            return;
        }
        if (now.isBefore(last.plus(OFFLINE_AFTER))) return;
        String id = UUID.randomUUID().toString();
        db.sql("INSERT INTO " + kind.alerts + "(id," + kind.key + ",alert_type,last_valid_at,detected_at) VALUES(?,?,?,?,?)")
                .params(id, subject, kind.type, MonitorTime.utc(last), MonitorTime.utc(now)).update();

    }

    void resetRecovery(Signal kind, String subject) {
        kind.resetRecovery(db, subject);
    }

    void observeRecovery(Signal kind, String subject, UUID sessionId, Instant now) {
        var alert = activeAlert(kind, subject).orElse(null);
        if (alert == null) return;
        Instant previous = alert.lastCounted();
        var received = MonitorTime.utc(now);
        if (previous == null || expired(previous, now)) {
            db.sql("UPDATE " + kind.alerts + " SET recovery_session=?,first_at=?,second_at=NULL WHERE id=?")
                    .params(sessionId.toString(), received, alert.id()).update();
        } else if (!now.isBefore(previous.plus(MIN_RECOVERY_INTERVAL))) {
            String field = alert.secondAt() == null ? "second_at" : "recovered_at";
            db.sql("UPDATE " + kind.alerts + " SET " + field + "=? WHERE id=?").params(received, alert.id()).update();
            if (kind == Signal.HOST && alert.secondAt() != null) {
                sampling.openRecoveryWindows(subject, received);
                db.sql("UPDATE collector SET unconfirmed=FALSE,resume_since=? WHERE host_id=? AND unconfirmed=TRUE AND NOT EXISTS "
                        + "(SELECT 1 FROM monitoring_pause p WHERE p.subject_type='COLLECTOR' AND p.active_subject=collector.id)")
                        .params(received,subject).update();
            }
        }

    }
}

@Component
@ConditionalOnProperty(name="workshop.scan.enabled", matchIfMissing=true)
record HostScanJob(HostMonitoring monitoring) {
    @Scheduled(fixedDelay=1000)
    void run() { monitoring.scan(); }
}
