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
    private final JdbcClient db;
    private final MonitorTime time;
    private final TransactionTemplate transactions;

    HostMonitoring(JdbcClient db, MonitorTime time, TransactionTemplate transactions) {
        this.db = db;
        this.time = time;
        this.transactions = transactions;
    }

    // Ingestion and scanning both serialize on host.id before reading signal or alert state.
    void scan() {
        Instant snapshot = time.now();
        var ids = db.sql("""
                SELECT h.id FROM host h LEFT JOIN host_alert a ON a.active_host=h.id
                WHERE (a.id IS NULL AND h.last_heartbeat <= ?)
                   OR (a.first_at IS NOT NULL AND COALESCE(a.second_at,a.first_at) < ?)
                ORDER BY h.id
                """).params(MonitorTime.utc(snapshot.minusSeconds(20)), MonitorTime.utc(snapshot.minusSeconds(10)))
                .query(String.class).list();
        for (var id : ids) {
            transactions.executeWithoutResult(status -> {
                var last = db.sql("SELECT last_heartbeat FROM host WHERE id=? FOR UPDATE").param(id)
                        .query(LocalDateTime.class).single().toInstant(ZoneOffset.UTC);
                detect(id, last, time.now());
            });
        }
    }

    private HostAlert detect(String host, Instant last, Instant now) {
        var active = db.sql("SELECT * FROM host_alert WHERE active_host=? AND alert_type=?")
                .params(host, HostAlert.TYPE).query(HostAlert.ROW).optional();
        if (active.isPresent()) {
            var alert = active.get();
            if (alert.lastCounted() != null && now.isAfter(alert.lastCounted().plusSeconds(10))) {
                resetRecovery(host);
            }
            return alert;
        }
        if (last == null || now.isBefore(last.plusSeconds(20))) return null;
        String id = UUID.randomUUID().toString();
        db.sql("INSERT INTO host_alert(id,host_id,alert_type,last_valid_at,detected_at) VALUES(?,?,?,?,?)")
                .params(id, host, HostAlert.TYPE, MonitorTime.utc(last), MonitorTime.utc(now)).update();
        return new HostAlert(id, host, last, now, null, null, null, null);
    }

    void resetRecovery(String host) {
        db.sql("UPDATE host_alert SET recovery_session=NULL,first_at=NULL,second_at=NULL WHERE active_host=?")
                .param(host).update();
    }

    boolean accept(String host, Ingest.Pulse pulse, Instant now) {
        var last = db.sql("SELECT last_heartbeat FROM host WHERE id=?").param(host).query(LocalDateTime.class).optional()
                .map(value -> value.toInstant(ZoneOffset.UTC));
        var alert = detect(host, last.orElse(null), now);
        if (alert == null) return true;
        if (pulse.sentAt().isBefore(alert.lastValidAt().plusSeconds(20))) return false;
        Instant previous = alert.lastCounted();
        var received = MonitorTime.utc(now);
        if (previous == null || now.isAfter(previous.plusSeconds(10))) {
            db.sql("UPDATE host_alert SET recovery_session=?,first_at=?,second_at=NULL WHERE id=?")
                    .params(pulse.sessionId().toString(), received, alert.id()).update();
        } else if (!now.isBefore(previous.plusSeconds(3))) {
            String field = alert.secondAt() == null ? "second_at" : "recovered_at";
            db.sql("UPDATE host_alert SET " + field + "=? WHERE id=?").params(received, alert.id()).update();
        }
        return true;
    }
}

@Component
@ConditionalOnProperty(name="workshop.scan.enabled", matchIfMissing=true)
record HostScanJob(HostMonitoring monitoring) {
    @Scheduled(fixedDelay=1000)
    void run() { monitoring.scan(); }
}
