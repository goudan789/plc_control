package com.plccontrol;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

import static com.plccontrol.WarehouseLedger.quantity;
import static com.plccontrol.WarehouseLedger.utc;

@Component
class ReceiptCorrectionPreparations {
    private static final String MOVED_STOCK = """
            SELECT b.id AS batch_id, l.id AS location_id, l.code AS location_code,
                b.specification->>'$.unit' AS unit, SUM(m.quantity) AS balance
            FROM warehouse_batch b JOIN warehouse_stock_movement m ON m.batch_id = b.id
            JOIN warehouse_location l ON l.id = m.location_id
            WHERE b.receipt_id = ? AND b.source_version = ?
            GROUP BY b.id, l.id, l.code, b.specification HAVING SUM(m.quantity) <> 0 ORDER BY b.id, l.code
            """;

    record Preparation(String preparationId, long sourceVersion, String status, String reason, String startedBy,
                       String startedAt, boolean reversalStarted, String finishReason, String finishedBy, String finishedAt) {}
    record BlockedLine(String inboundId, String contractLineId, String batchId, String locationId, String locationCode, String unit,
                       String requiredQuantity, String onHandQuantity, String shortageQuantity, String unreturnedQuantity, boolean frozen) {}
    record RemainingStock(String batchId, String locationId, String locationCode, String unit, String quantity) {}
    record Progress(String receiptId, long sourceVersion, Preparation preparation, List<Preparation> history, int confirmedInbounds,
                    int reversedInbounds, List<BlockedLine> blockedLines, List<RemainingStock> remainingStock) {}
    private record InboundState(String id, String status) {}

    private final JdbcClient db;
    private final WarehouseLedger ledger;

    ReceiptCorrectionPreparations(JdbcClient db, WarehouseLedger ledger) {
        this.db = db;
        this.ledger = ledger;
    }

    static ApiError preparing() {
        return new ApiError(409, "RECEIPT_CORRECTION_PREPARATION", "该磅单正在更正准备，暂停入库和发料");
    }

    void requireInboundAllowed(String receiptId, long version) {
        if (active(receiptId, version)) throw preparing().with("receiptId", receiptId).with("sourceVersion", version);
    }

    boolean active(String receiptId, long version) {
        return db.sql("""
                SELECT EXISTS(SELECT 1 FROM warehouse_receipt_preparation WHERE active_receipt_id = ? AND source_version = ?)
                """).params(receiptId, version).query(Boolean.class).single();
    }

    void start(String receiptId, long version, String actor, String reason) {
        if (active(receiptId, version)) throw preparing().with("receiptId", receiptId).with("sourceVersion", version);
        db.sql("""
                INSERT INTO warehouse_receipt_preparation(id, receipt_id, source_version, status, reason, started_by, started_at)
                VALUES (?, ?, ?, 'ACTIVE', ?, ?, UTC_TIMESTAMP(6))
                """).params(UUID.randomUUID().toString(), receiptId, version, reason, actor).update();
    }

    void cancel(String receiptId, long version, String actor, String reason) {
        int updated = db.sql("""
                UPDATE warehouse_receipt_preparation SET status = 'CANCELLED', finish_reason = ?, finished_by = ?, finished_at = UTC_TIMESTAMP(6)
                WHERE active_receipt_id = ? AND source_version = ? AND NOT reversal_started
                """).params(reason, actor, receiptId, version).update();
        if (updated == 0) {
            if (active(receiptId, version)) {
                throw new ApiError(409, "CORRECTION_PREPARATION_ALREADY_REVERSED", "已发生入库冲销，须继续办理正式到货更正");
            }
            throw new ApiError(409, "CORRECTION_PREPARATION_NOT_ACTIVE", "该磅单没有正在进行的更正准备");
        }
    }

    void markInboundReversed(String receiptId, long version) {
        db.sql("""
                UPDATE warehouse_receipt_preparation SET reversal_started = TRUE WHERE active_receipt_id = ? AND source_version = ?
                """).params(receiptId, version).update();
    }

    void completeForPurchaseReversal(String receiptId, long version, String actor, String reason) {
        var progress = progress(receiptId, version);
        if (progress.confirmedInbounds() > 0) {
            throw new ApiError(409, "RECEIPT_HAS_WAREHOUSE_INBOUND", "此磅单已入库，须先处理对应的仓库入库记录")
                    .with("confirmedInbounds", progress.confirmedInbounds()).with("blockedLines", progress.blockedLines());
        }
        if (progress.reversedInbounds() > 0 && !active(receiptId, version)) {
            throw new ApiError(409, "CORRECTION_PREPARATION_REQUIRED", "该磅单曾入库，须先发起更正准备");
        }
        if (!progress.remainingStock().isEmpty()) {
            throw new ApiError(409, "RECEIPT_WAREHOUSE_STOCK_REMAINS", "原到货版本仍有库存余额，请核对仓库记录")
                    .with("remainingStock", progress.remainingStock());
        }
        db.sql("""
                UPDATE warehouse_receipt_preparation SET status = 'COMPLETED', finish_reason = ?, finished_by = ?, finished_at = UTC_TIMESTAMP(6)
                WHERE active_receipt_id = ? AND source_version = ?
                """).params(reason, actor, receiptId, version).update();
    }

    Progress progress(String receiptId, long version) {
        var history = db.sql("""
                SELECT p.*, starter.username AS starter_name, finisher.username AS finisher_name
                FROM warehouse_receipt_preparation p JOIN workshop_user starter ON starter.id = p.started_by
                LEFT JOIN workshop_user finisher ON finisher.id = p.finished_by
                WHERE p.receipt_id = ? ORDER BY p.started_at DESC, p.id
                """).param(receiptId).query((row, index) -> new Preparation(row.getString("id"), row.getLong("source_version"),
                row.getString("status"), row.getString("reason"), row.getString("starter_name"), utc(row, "started_at"),
                row.getBoolean("reversal_started"), row.getString("finish_reason"), row.getString("finisher_name"),
                utc(row, "finished_at"))).list();
        var current = history.stream().filter(item -> item.sourceVersion() == version).findFirst().orElse(null);
        var inbounds = db.sql("""
                SELECT id, status FROM warehouse_inbound WHERE receipt_id = ? AND source_version = ? AND status IN ('CONFIRMED', 'REVERSED')
                ORDER BY created_at, id
                """).params(receiptId, version).query(InboundState.class).list();
        var confirmed = inbounds.stream().filter(item -> "CONFIRMED".equals(item.status())).map(InboundState::id).toList();
        var blocked = confirmed.stream().flatMap(id -> ledger.originalInboundMovements(id).stream()).flatMap(original -> {
            var stock = ledger.inboundBalance(original);
            if (!stock.frozen() && stock.shortage().signum() == 0 && stock.issuedOut().signum() == 0) return java.util.stream.Stream.empty();
            return java.util.stream.Stream.of(new BlockedLine(original.sourceId(), original.contractLineId(), original.batchId(),
                    original.locationId(), original.locationCode(), original.specification().unit(), original.quantity(),
                    quantity(stock.available()), quantity(stock.shortage()), quantity(stock.issuedOut()), stock.frozen()));
        }).toList();
        var remaining = confirmed.isEmpty() ? db.sql(MOVED_STOCK).params(receiptId, version).query((row, index) ->
                new RemainingStock(row.getString("batch_id"), row.getString("location_id"), row.getString("location_code"),
                        row.getString("unit"), quantity(row.getBigDecimal("balance")))).list() : List.<RemainingStock>of();
        return new Progress(receiptId, version, current, history, confirmed.size(), inbounds.size() - confirmed.size(), blocked, remaining);
    }
}
