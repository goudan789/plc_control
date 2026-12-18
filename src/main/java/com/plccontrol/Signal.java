package com.plccontrol;

/** Table names are fixed by signal kind. Both signals lock their owning host first. */
enum Signal {
    HOST("host", "ingest_session", "heartbeat_receipt", "replaced_startup", "HOST_HEARTBEAT_LOST"),
    COLLECTOR("collector", "collector_session", "collector_receipt", "collector_replaced", "COLLECTOR_HEARTBEAT_LOST");

    final String table, sessions, receipts, replaced, type, key, alerts, active;
    Signal(String table, String sessions, String receipts, String replaced, String type) {
        this.table = table;
        this.sessions = sessions;
        this.receipts = receipts;
        this.replaced = replaced;
        this.type = type;
        this.key = table + "_id";
        this.alerts = table + "_alert";
        this.active = "active_" + table;
    }

    void resetRecovery(org.springframework.jdbc.core.simple.JdbcClient db, String subject) {
        db.sql("UPDATE " + alerts + " SET recovery_session=NULL,first_at=NULL,second_at=NULL WHERE " + active + "=?")
                .param(subject).update();
    }
}
