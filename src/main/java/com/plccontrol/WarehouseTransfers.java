package com.plccontrol;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static com.plccontrol.WarehouseAccess.ACTOR;
import static com.plccontrol.WarehouseAccess.API_PATH;

@RestController
@RequestMapping(API_PATH + "/transfers")
class WarehouseTransfers {
    private static final String CREATE_TRANSFER = "CREATE_TRANSFER";
    private final JdbcClient db;
    private final WarehouseLedger ledger;

    private record Input(String batchId, String fromLocationId, String toLocationId, BigDecimal quantity,
                         String note, String requestId) {
        static Input read(JsonNode body) {
            PlanDraft.requireObject(body, Set.of("batchId", "fromLocationId", "toLocationId", "quantity", "note", "requestId"), "");
            return new Input(PlanDraft.readId(body, "batchId", "", true).toString(),
                    PlanDraft.readId(body, "fromLocationId", "", true).toString(),
                    PlanDraft.readId(body, "toLocationId", "", true).toString(),
                    PlanDraft.decimal(body, "quantity", "", true, true).setScale(3),
                    PlanDraft.text(body, "note", "", 500, false), PlanDraft.readId(body, "requestId", "", true).toString());
        }
    }

    private record Transfer(String transferId, String batchId, String fromLocationId, String toLocationId, String quantity,
                            String note, String actorId, String occurredAt) {}

    record Detail(String transferId, String batchId, String fromLocationId, String toLocationId, String quantity,
                  String note, String actorId, String actorName, String occurredAt, String targetBalance,
                  List<WarehouseLedger.Movement> movements) {}

    WarehouseTransfers(JdbcClient db, WarehouseLedger ledger) {
        this.db = db;
        this.ledger = ledger;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Detail create(@RequestAttribute(ACTOR) String actor, @RequestBody JsonNode body) {
        var input = Input.read(body);
        ledger.lock();
        return ledger.replay(actor, CREATE_TRANSFER, "", input.requestId(), input, Detail.class).orElseGet(() -> {
            if (input.fromLocationId().equals(input.toLocationId())) {
                throw ApiError.field("toLocationId", "目标库位须与原库位不同");
            }
            String id = UUID.randomUUID().toString();
            ledger.postTransfer(id, input.batchId(), input.fromLocationId(), input.toLocationId(), input.quantity(), actor);
            db.sql("""
                    INSERT INTO warehouse_transfer(id, batch_id, from_location_id, to_location_id, quantity, note, actor_id, occurred_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, UTC_TIMESTAMP(6))
                    """).params(id, input.batchId(), input.fromLocationId(), input.toLocationId(),
                    input.quantity(), input.note(), actor).update();
            return ledger.remember(actor, CREATE_TRANSFER, "", input.requestId(), input, detail(id));
        });
    }

    @GetMapping("/{transferId}")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Detail get(@PathVariable UUID transferId) {
        return detail(transferId.toString());
    }

    private Detail detail(String id) {
        var transfer = db.sql("SELECT * FROM warehouse_transfer WHERE id = ?").param(id)
                .query((row, index) -> new Transfer(row.getString("id"), row.getString("batch_id"), row.getString("from_location_id"),
                        row.getString("to_location_id"), WarehouseLedger.quantity(row.getBigDecimal("quantity")), row.getString("note"),
                        row.getString("actor_id"), WarehouseLedger.utc(row, "occurred_at")))
                .optional().orElseThrow(() -> new ApiError(404, "TRANSFER_NOT_FOUND", "找不到移库记录"));
        var movements = ledger.transferMovements(id);
        var targetMovement = movements.stream().filter(move -> move.locationId().equals(transfer.toLocationId())).findFirst()
                .orElseThrow(() -> new IllegalStateException("Missing destination movement for transfer " + id));
        return new Detail(transfer.transferId(), transfer.batchId(), transfer.fromLocationId(), transfer.toLocationId(), transfer.quantity(),
                transfer.note(), transfer.actorId(), targetMovement.actorName(), transfer.occurredAt(), targetMovement.balanceAfter(), movements);
    }
}
