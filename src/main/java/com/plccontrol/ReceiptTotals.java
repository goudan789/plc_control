package com.plccontrol;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.plccontrol.ContractAllocations.quantity;

@Component
class ReceiptTotals {
    record Share(String contractLineId, String planLineId) {}
    record Batch(String receiptId, String deliveryNo, String arrivedAt, String status) {}
    record UnresolvedBatch(String receiptId, String deliveryNo, String status) {}
    record BatchQuantity(String unit, String weighedQuantity, String acceptedQuantity, String returnedQuantity,
                         Long acceptedCoilCount, boolean coilCountComplete) {}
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
                SELECT r.id AS receipt_id, r.delivery_no,
                    CASE WHEN prep.id IS NOT NULL THEN 'CORRECTION_PREPARATION' ELSE r.status END AS status
                FROM purchase_receipt r LEFT JOIN warehouse_receipt_preparation prep ON prep.active_receipt_id = r.id
                    AND prep.source_version = r.version
                WHERE r.contract_id = ? AND (r.status NOT IN ('DRAFT', 'POSTED', 'RETURNED') OR prep.id IS NOT NULL)
                ORDER BY r.arrived_at, r.id LIMIT 1
                """).param(contractId).query(UnresolvedBatch.class).optional();
    }

    Map<String, List<BatchQuantity>> batchQuantities(Collection<String> receiptIds) {
        if (receiptIds.isEmpty()) return Map.of();
        var grouped = new HashMap<String, List<BatchQuantity>>();
        db.sql("""
                SELECT l.receipt_id, JSON_UNQUOTE(JSON_EXTRACT(c.specification, '$.specification.unit')) AS unit,
                       SUM(l.weighed_quantity) AS weighed, SUM(l.accepted_quantity) AS accepted,
                       SUM(l.returned_quantity) AS returned, SUM(l.accepted_coil_count) AS coils,
                       SUM(l.accepted_quantity > 0 AND l.accepted_coil_count IS NULL) = 0 AS coils_complete
                FROM purchase_receipt_line l JOIN purchase_contract_line c ON c.id = l.contract_line_id
                WHERE l.receipt_id IN (:ids)
                GROUP BY l.receipt_id, unit ORDER BY l.receipt_id, unit
                """).param("ids", receiptIds).query((row, index) -> Map.entry(row.getString("receipt_id"),
                new BatchQuantity(row.getString("unit"), quantity(row.getBigDecimal("weighed")),
                        quantity(row.getBigDecimal("accepted")), quantity(row.getBigDecimal("returned")),
                        row.getObject("coils", Long.class), row.getBoolean("coils_complete"))))
                .list().forEach(entry -> grouped.computeIfAbsent(entry.getKey(), key -> new ArrayList<>()).add(entry.getValue()));
        return grouped;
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
