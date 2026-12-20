package com.plccontrol;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Component
class ReceiptTotals {
    record Share(String contractLineId, String planLineId) {}
    record Batch(String receiptId, String deliveryNo, String arrivedAt, String status) {}
    record UnresolvedBatch(String receiptId, String deliveryNo, String status) {}
    record Line(BigDecimal quantity, Long coilCount, boolean coilCountComplete) {
        static final Line EMPTY = new Line(BigDecimal.ZERO, null, true);
    }

    private final JdbcClient db;

    ReceiptTotals(JdbcClient db) {
        this.db = db;
    }

    List<Batch> recentBatches(String contractId) {
        return db.sql("""
                SELECT id, delivery_no, arrived_at, status FROM purchase_receipt
                WHERE contract_id = ? ORDER BY arrived_at DESC, id DESC LIMIT 10
                """).param(contractId).query((row, index) -> new Batch(row.getString("id"), row.getString("delivery_no"),
                row.getObject("arrived_at", LocalDateTime.class).toInstant(ZoneOffset.UTC).toString(), row.getString("status"))).list();
    }

    Optional<UnresolvedBatch> unresolvedBatch(String contractId) {
        return db.sql("""
                SELECT id AS receipt_id, delivery_no, status FROM purchase_receipt
                WHERE contract_id = ? AND status NOT IN ('DRAFT', 'POSTED', 'RETURNED')
                ORDER BY arrived_at, id LIMIT 1
                """).param(contractId).query(UnresolvedBatch.class).optional();
    }

    Map<String, Line> lines(String contractId) {
        var values = new HashMap<String, Line>();
        db.sql("""
                SELECT l.contract_line_id, SUM(l.accepted_quantity) AS quantity, SUM(l.accepted_coil_count) AS coils,
                       COUNT(l.accepted_coil_count) = COUNT(*) AS coils_complete
                FROM purchase_receipt r JOIN purchase_receipt_line l ON l.receipt_id = r.id
                WHERE r.contract_id = ? AND r.status = 'POSTED' AND l.accepted_quantity > 0
                GROUP BY l.contract_line_id
                """).param(contractId).query((row, index) -> Map.entry(row.getString("contract_line_id"),
                new Line(row.getBigDecimal("quantity"), row.getObject("coils", Long.class), row.getBoolean("coils_complete"))))
                .list().forEach(entry -> values.put(entry.getKey(), entry.getValue()));
        return values;
    }

    Map<Share, BigDecimal> shares(Collection<String> planLineIds) {
        if (planLineIds.isEmpty()) return Map.of();
        var values = new HashMap<Share, BigDecimal>();
        db.sql("""
                SELECT a.contract_line_id, a.plan_line_id, SUM(a.quantity) AS quantity
                FROM purchase_receipt_allocation a JOIN purchase_receipt r ON r.id = a.receipt_id
                WHERE r.status = 'POSTED' AND a.plan_line_id IN (:ids)
                GROUP BY a.contract_line_id, a.plan_line_id
                """).param("ids", planLineIds).query((row, index) -> Map.entry(
                new Share(row.getString("contract_line_id"), row.getString("plan_line_id")), row.getBigDecimal("quantity")))
                .list().forEach(entry -> values.put(entry.getKey(), entry.getValue()));
        return values;
    }
}
