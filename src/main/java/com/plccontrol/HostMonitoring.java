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
                """).params(MonitorTime.utc(snapshot.minus(OFFLINE_AFTER)), MonitorTime.utc(snapshot.minus(MAX_RECOVERY_INTERVAL)))
                .query(String.class).list();
        for (var id : ids) {
            transactions.executeWithoutResult(status -> {
                db.sql("SELECT last_heartbeat FROM host WHERE id=? FOR UPDATE SKIP LOCKED").param(id)
                        .query(LocalDateTime.class).optional()
                        .ifPresent(last -> detect(id, last.toInstant(ZoneOffset.UTC), time.now()));
            });
        }
    }

    private Optional<HostAlert> activeAlert(String host) {
        return db.sql("SELECT * FROM host_alert WHERE active_host=? AND alert_type=?")
                .params(host, HostAlert.TYPE).query(HostAlert.ROW).optional();
    }

    private boolean expired(Instant previous, Instant now) {
        return previous != null && now.isAfter(previous.plus(MAX_RECOVERY_INTERVAL));
    }

    private void detect(String host, Instant last, Instant now) {
        var active = activeAlert(host);
        if (active.isPresent()) {
            if (expired(active.get().lastCounted(), now)) resetRecovery(host);
            return;
        }
        if (now.isBefore(last.plus(OFFLINE_AFTER))) return;
        String id = UUID.randomUUID().toString();
        db.sql("INSERT INTO host_alert(id,host_id,alert_type,last_valid_at,detected_at) VALUES(?,?,?,?,?)")
                .params(id, host, HostAlert.TYPE, MonitorTime.utc(last), MonitorTime.utc(now)).update();

    }

    void resetRecovery(String host) {
        db.sql("UPDATE host_alert SET recovery_session=NULL,first_at=NULL,second_at=NULL WHERE active_host=?")
                .param(host).update();
    }

    void observeRecovery(String host, UUID sessionId, Instant now) {
        var alert = activeAlert(host).orElse(null);
        if (alert == null) return;
        Instant previous = alert.lastCounted();
        var received = MonitorTime.utc(now);
        if (previous == null || expired(previous, now)) {
            db.sql("UPDATE host_alert SET recovery_session=?,first_at=?,second_at=NULL WHERE id=?")
                    .params(sessionId.toString(), received, alert.id()).update();
        } else if (!now.isBefore(previous.plus(MIN_RECOVERY_INTERVAL))) {
            String field = alert.secondAt() == null ? "second_at" : "recovered_at";
            db.sql("UPDATE host_alert SET " + field + "=? WHERE id=?").params(received, alert.id()).update();
        }

    }
}

@Component
@ConditionalOnProperty(name="workshop.scan.enabled", matchIfMissing=true)
record HostScanJob(HostMonitoring monitoring) {
    @Scheduled(fixedDelay=1000)
    void run() { monitoring.scan(); }
}
