package com.plccontrol;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static com.plccontrol.WarehouseAccess.ACTOR;
import static com.plccontrol.WarehouseAccess.API_PATH;
import static com.plccontrol.WarehouseLedger.quantity;

@RestController
class WarehouseMaterialReturns {
    private static final String ACTION = "REGISTER_MATERIAL_RETURN";
    static final String RETURNED_FOR_ALLOCATION = """
            COALESCE((SELECT SUM(returned.quantity) FROM warehouse_material_return_line rl
                JOIN warehouse_stock_movement returned ON returned.id = rl.movement_id
                WHERE rl.issue_allocation_id = a.id), 0)
            """;
    private final JdbcClient db;
    private final WarehouseLedger ledger;
    private final WarehouseMaterialRequests requests;

    private record LineInput(String issueAllocationId, BigDecimal quantity) {}
    private record OriginalAllocation(String requestLineId, String batchId, String locationId, BigDecimal returnableQuantity) {}
    private record ReturnInput(long version, String requestId, String reason, List<LineInput> lines) {
        static ReturnInput read(JsonNode body) {
            PlanDraft.requireObject(body, Set.of("version", "requestId", "reason", "lines"), "");
            var rows = body.path("lines");
            if (!rows.isArray() || rows.isEmpty() || rows.size() > 100) {
                throw ApiError.field("lines", "请填写 1 到 100 行实际退料");
            }
            var lines = new ArrayList<LineInput>();
            for (int i = 0; i < rows.size(); i++) {
                String prefix = "lines[" + i + "].";
                var row = rows.get(i);
                PlanDraft.requireObject(row, Set.of("issueAllocationId", "quantity"), prefix);
                lines.add(new LineInput(PlanDraft.readId(row, "issueAllocationId", prefix, true).toString(),
                        PlanDraft.decimal(row, "quantity", prefix, true, true).setScale(3)));
            }
            return new ReturnInput(PlanDraft.readVersion(body, true), PlanDraft.readId(body, "requestId", "", true).toString(),
                    PlanDraft.text(body, "reason", "", 500, true), lines);
        }
    }

    WarehouseMaterialReturns(JdbcClient db, WarehouseLedger ledger, WarehouseMaterialRequests requests) {
        this.db = db;
        this.ledger = ledger;
        this.requests = requests;
    }

    @PostMapping(API_PATH + "/issues/{issueId}/returns")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional(isolation = Isolation.READ_COMMITTED)
    WarehouseMaterialRequests.Detail register(@PathVariable UUID issueId, @RequestAttribute(ACTOR) String actor, @RequestBody JsonNode body) {
        var input = ReturnInput.read(body);
        String id = issueId.toString();
        ledger.lock();
        return ledger.replay(actor, ACTION, id, input.requestId(), input, WarehouseMaterialRequests.Detail.class).orElseGet(() -> {
            var order = requests.orderByIssue(id);
            requests.requireVersion(order, input.version());
            String returnId = UUID.randomUUID().toString();
            db.sql("""
                    INSERT INTO warehouse_material_return(id, issue_id, reason, actor_id, occurred_at)
                    VALUES (?, ?, ?, ?, UTC_TIMESTAMP(6))
                    """).params(returnId, id, input.reason(), actor).update();
            for (int i = 0; i < input.lines().size(); i++) {
                var line = input.lines().get(i);
                var original = originalAllocation(id, line.issueAllocationId(), i);
                if (original.returnableQuantity().compareTo(line.quantity()) < 0) {
                    throw new ApiError(409, "RETURN_EXCEEDS_ISSUED", "累计退料量不能超过原发料分配数量")
                            .with("issueAllocationId", line.issueAllocationId())
                            .with("remainingQuantity", quantity(original.returnableQuantity()));
                }
                String movementId = ledger.postMaterialReturn(returnId, original.batchId(), original.locationId(), line.quantity(), actor);
                db.sql("""
                        INSERT INTO warehouse_material_return_line(id, return_id, issue_allocation_id, movement_id, position)
                        VALUES (?, ?, ?, ?, ?)
                        """).params(UUID.randomUUID().toString(), returnId, line.issueAllocationId(), movementId, i).update();
                db.sql("UPDATE warehouse_material_request_line SET returned_quantity = returned_quantity + ? WHERE id = ?")
                        .params(line.quantity(), original.requestLineId()).update();
            }
            db.sql("UPDATE warehouse_material_request SET version = version + 1 WHERE id = ?").param(order.materialRequestId()).update();
            requests.appendEvent(order.materialRequestId(), "RETURNED", actor, input.reason());
            return ledger.remember(actor, ACTION, id, input.requestId(), input, requests.detail(requests.orderByIssue(id), actor));
        });
    }

    private OriginalAllocation originalAllocation(String issueId, String allocationId, int position) {
        return db.sql("""
                SELECT a.request_line_id, issued.batch_id, issued.location_id,
                    -issued.quantity - %s AS remaining
                FROM warehouse_material_issue_allocation a
                JOIN warehouse_stock_movement issued ON issued.id = a.movement_id
                WHERE a.id = ? AND a.issue_id = ?
                """.formatted(RETURNED_FOR_ALLOCATION)).params(allocationId, issueId).query((row, index) -> new OriginalAllocation(row.getString("request_line_id"),
                row.getString("batch_id"), row.getString("location_id"), row.getBigDecimal("remaining"))).optional()
                .orElseThrow(() -> ApiError.field("lines[" + position + "].issueAllocationId", "该分配不属于当前发料单"));
    }
}
