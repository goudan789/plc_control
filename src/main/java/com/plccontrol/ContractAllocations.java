package com.plccontrol;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Component
class ContractAllocations {
    private final JdbcClient db;
    private final ReceiptTotals receiptTotals;

    ContractAllocations(JdbcClient db, ReceiptTotals receiptTotals) {
        this.db = db;
        this.receiptTotals = receiptTotals;
    }

    record Specification(String materialCode, String material, String grade, String unit,
                         String widthMm, String thicknessMm, String widthToleranceMm, String thicknessToleranceMm) {}
    record Source(String planLineId, String planId, String planNumber, String department, int planLinePosition, String status,
                  String materialName, Specification specification, BigDecimal demand) {}
    record Link(String planLineId, String contractId, String contractLineId, String contractNumber, String supplierName,
                String status, String quantity) {}
    record Commitment(String planLineId, String demandQuantity, String signedQuantity, String availableQuantity,
                      String acceptedQuantity, String signedOutstandingQuantity, List<Link> contracts) {}

    void lockPlanLines(Collection<String> ids) {
        // Acquire the same global ordering even when contracts split and overlap several plans.
        ids.stream().distinct().sorted().forEach(id ->
                db.sql("SELECT id FROM purchase_plan_line WHERE id = ? FOR UPDATE").param(id).query(String.class).optional());
    }

    Map<String, Source> sources(Collection<String> ids) {
        if (ids.isEmpty()) return Map.of();
        var result = new LinkedHashMap<String, Source>();
        db.sql("""
                SELECT l.*, p.number AS plan_number, p.department, p.status
                FROM purchase_plan_line l JOIN purchase_plan p ON p.id = l.plan_id WHERE l.id IN (:ids)
                """).param("ids", ids).query((row, index) -> new Source(
                row.getString("id"), row.getString("plan_id"), row.getString("plan_number"), row.getString("department"),
                row.getInt("position") + 1, row.getString("status"), row.getString("material_name"), new Specification(
                        row.getString("material_code"), row.getString("material"), row.getString("grade"), row.getString("unit"),
                        row.getString("width_mm"), row.getString("thickness_mm"), row.getString("width_tolerance_mm"),
                        row.getString("thickness_tolerance_mm")), row.getBigDecimal("quantity"))).list()
                .forEach(source -> result.put(source.planLineId(), source));
        return result;
    }

    Map<String, BigDecimal> occupied(Collection<String> ids) {
        if (ids.isEmpty()) return Map.of();
        var totals = new HashMap<String, BigDecimal>();
        var received = receiptTotals.shares(ids);
        db.sql("""
                SELECT a.plan_line_id, a.contract_line_id, a.quantity, c.status
                FROM purchase_contract_allocation a
                JOIN purchase_contract_line l ON l.id = a.contract_line_id
                JOIN purchase_contract c ON c.id = l.contract_id
                WHERE c.status IN ('ACTIVE', 'CLOSED') AND a.plan_line_id IN (:ids)
                """).param("ids", ids).query((row, index) -> {
                    var share = new ReceiptTotals.Share(row.getString("contract_line_id"), row.getString("plan_line_id"));
                    return Map.entry(share.planLineId(), occupiedQuantity(row.getString("status"), row.getBigDecimal("quantity"),
                            received.getOrDefault(share, BigDecimal.ZERO)));
                }).list().forEach(entry -> totals.merge(entry.getKey(), entry.getValue(), BigDecimal::add));
        return totals;
    }

    List<Commitment> commitments(List<PurchasePlans.Line> lines, boolean current) {
        if (lines.isEmpty()) return List.of();
        var ids = lines.stream().map(PurchasePlans.Line::planLineId).toList();
        var received = current ? receiptTotals.shares(ids) : Map.<ReceiptTotals.Share, BigDecimal>of();
        var grouped = new HashMap<String, List<Link>>();
        if (current) {
            db.sql("""
                    SELECT a.plan_line_id, c.id AS contract_id, l.id AS contract_line_id, c.number AS contract_number,
                           s.name AS supplier_name, c.status, a.quantity
                    FROM purchase_contract_allocation a
                    JOIN purchase_contract_line l ON l.id = a.contract_line_id
                    JOIN purchase_contract c ON c.id = l.contract_id
                    JOIN purchase_supplier s ON s.id = c.supplier_id
                    WHERE a.plan_line_id IN (:ids)
                    ORDER BY c.signed_on DESC, c.number, l.position
                    """).param("ids", ids).query(Link.class).list().forEach(link ->
                    grouped.computeIfAbsent(link.planLineId(), ignored -> new ArrayList<>()).add(link));
        }
        return lines.stream().map(line -> {
            var linked = grouped.getOrDefault(line.planLineId(), List.of());
            BigDecimal signed = linked.stream().filter(link -> "ACTIVE".equals(link.status()))
                    .map(link -> new BigDecimal(link.quantity())).reduce(BigDecimal.ZERO, BigDecimal::add);
            BigDecimal accepted = BigDecimal.ZERO;
            BigDecimal outstanding = BigDecimal.ZERO;
            BigDecimal occupied = BigDecimal.ZERO;
            for (var link : linked) {
                var share = new ReceiptTotals.Share(link.contractLineId(), link.planLineId());
                var actual = received.getOrDefault(share, BigDecimal.ZERO);
                var assigned = new BigDecimal(link.quantity());
                accepted = accepted.add(actual);
                occupied = occupied.add(occupiedQuantity(link.status(), assigned, actual));
                if ("ACTIVE".equals(link.status())) {
                    outstanding = outstanding.add(assigned.subtract(actual).max(BigDecimal.ZERO));
                }
            }
            BigDecimal demand = new BigDecimal(line.quantity());
            return new Commitment(line.planLineId(), quantity(demand), quantity(signed),
                    quantity(demand.subtract(occupied).max(BigDecimal.ZERO)), quantity(accepted), quantity(outstanding), linked);
        }).toList();
    }

    private static BigDecimal occupiedQuantity(String status, BigDecimal signed, BigDecimal received) {
        return switch (status) {
            case "ACTIVE" -> signed.max(received);
            case "CLOSED" -> received;
            default -> BigDecimal.ZERO;
        };
    }

    static String quantity(BigDecimal number) {
        return number.setScale(3).toPlainString();
    }
}
