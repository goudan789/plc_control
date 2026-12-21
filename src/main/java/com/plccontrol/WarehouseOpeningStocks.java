package com.plccontrol;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static com.plccontrol.WarehouseAccess.ACTOR;
import static com.plccontrol.WarehouseAccess.API_PATH;
import static com.plccontrol.WarehouseLedger.*;

@RestController
@RequestMapping(API_PATH + "/opening-stocks")
class WarehouseOpeningStocks {
    private static final String CREATE = "CREATE_OPENING_STOCK";
    private static final String CONFIRM = "CONFIRM_OPENING_STOCK";
    private static final String SELECT = """
            SELECT o.*, l.code AS location_code, l.name AS location_name, l.frozen,
                creator.username AS created_by_name, confirmer.username AS confirmed_by_name
            FROM warehouse_opening_stock o
                JOIN warehouse_location l ON l.id = o.location_id
                JOIN workshop_user creator ON creator.id = o.created_by
                LEFT JOIN workshop_user confirmer ON confirmer.id = o.confirmed_by
            """;
    private final JdbcClient db;
    private final WarehouseLedger ledger;

    enum Status { DRAFT, CONFIRMED }

    record Opening(String openingId, Status status, long version, String batchId, MaterialSpecification specification,
                   String locationId, String locationCode, String locationName, boolean locationFrozen, String quantity, String sourceNote,
                   String createdByName, String createdAt, String confirmedBy, String confirmedByName, String confirmedAt) {}
    record Detail(Opening opening, List<Movement> movements) {}
    record OpeningPage(List<Opening> items, int page, int size, long total, boolean acceptingOpeningStock) {}

    private record Input(MaterialSpecification specification, UUID specificationId, String locationId, BigDecimal quantity,
                         String sourceNote, String requestId) {
        static Input read(JsonNode body) {
            PlanDraft.requireObject(body, Set.of("specification", "specificationId", "locationId", "quantity", "sourceNote", "requestId"), "");
            var specificationId = PlanDraft.readId(body, "specificationId", "", false);
            var spec = body.path("specification");
            if (specificationId != null && !spec.isMissingNode() && !spec.isNull()) {
                throw ApiError.field("specificationId", "请选择已有规格或填写新规格");
            }
            return new Input(specificationId == null ? MaterialSpecification.read(spec, "specification.") : null, specificationId,
                    PlanDraft.readId(body, "locationId", "", true).toString(), PlanDraft.decimal(body, "quantity", "", true, true).setScale(3),
                    PlanDraft.text(body, "sourceNote", "", 500, true), PlanDraft.readId(body, "requestId", "", true).toString());
        }
    }

    WarehouseOpeningStocks(JdbcClient db, WarehouseLedger ledger) {
        this.db = db;
        this.ledger = ledger;
    }

    @GetMapping
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    OpeningPage list(@RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int size) {
        validatePage(page, size);
        var total = db.sql("SELECT COUNT(*) FROM warehouse_opening_stock").query(Long.class).single();
        var items = paginate(db.sql(SELECT + " ORDER BY o.created_at DESC, o.id DESC"), page, size).query(this::mapOpening).list();
        return new OpeningPage(items, page, size, total, ledger.acceptsOpeningStock());
    }

    @GetMapping("/{openingId}")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Detail get(@PathVariable UUID openingId) {
        return detail(opening(openingId.toString()));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Detail create(@RequestAttribute(ACTOR) String actor, @RequestBody JsonNode body) {
        var input = Input.read(body);
        ledger.lock();
        return ledger.replay(actor, CREATE, "", input.requestId(), input, Detail.class).orElseGet(() -> {
            requireAccepting();
            ledger.location(input.locationId());
            var specification = input.specificationId() == null ? input.specification() :
                    ledger.registeredSpecification(input.specificationId())
                            .orElseThrow(() -> ApiError.field("specificationId", "找不到已登记的物料规格"));
            String id = UUID.randomUUID().toString();
            db.sql("""
                    INSERT INTO warehouse_opening_stock(id, location_id, material_name, specification, quantity, source_note,
                        version, created_by, created_at) VALUES (?, ?, ?, ?, ?, ?, 1, ?, UTC_TIMESTAMP(6))
                    """).params(id, input.locationId(), specification.materialName(), ledger.specificationJson(specification), input.quantity(),
                    input.sourceNote(), actor).update();
            return ledger.remember(actor, CREATE, "", input.requestId(), input, detail(opening(id)));
        });
    }

    @PostMapping("/{openingId}/confirm")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Detail confirm(@PathVariable UUID openingId, @RequestAttribute(ACTOR) String actor, @RequestBody JsonNode body) {
        var input = PlanDraft.Submit.read(body);
        String id = openingId.toString();
        String requestId = input.requestId().toString();
        ledger.lock();
        return ledger.replay(actor, CONFIRM, id, requestId, input, Detail.class).orElseGet(() -> {
            var current = opening(id);
            if (current.version() != input.version()) {
                throw new ApiError(409, "VERSION_CONFLICT", "期初单已更新，请刷新").with("version", current.version());
            }
            if (current.status() != Status.DRAFT) throw new ApiError(409, "OPENING_ALREADY_CONFIRMED", "此期初单已经入账");
            requireAccepting();
            ledger.requireOpenLocation(current.locationId());
            String batchId = ledger.createNonPurchaseBatch(current.specification());
            db.sql("""
                    UPDATE warehouse_opening_stock SET batch_id = ?, version = version + 1, confirmed_by = ?,
                        confirmed_at = UTC_TIMESTAMP(6) WHERE id = ?
                    """).params(batchId, actor, id).update();
            ledger.postOpeningStock(id, batchId, current.locationId(), new BigDecimal(current.quantity()), actor);
            return ledger.remember(actor, CONFIRM, id, requestId, input, detail(opening(id)));
        });
    }

    private void requireAccepting() {
        if (!ledger.acceptsOpeningStock()) {
            throw new ApiError(409, "OPENING_STOCK_CLOSED", "仓库已开始日常记账，期初库存入口已关闭。账实差异请通过盘点调整。");
        }
    }

    private Opening opening(String id) {
        return db.sql(SELECT + " WHERE o.id = ?").param(id).query(this::mapOpening)
                .optional().orElseThrow(() -> new ApiError(404, "OPENING_NOT_FOUND", "找不到期初库存单"));
    }

    private Opening mapOpening(ResultSet row, int index) throws SQLException {
        var batch = row.getString("batch_id");
        return new Opening(row.getString("id"), batch == null ? Status.DRAFT : Status.CONFIRMED, row.getLong("version"), batch,
                ledger.specification(row, "specification"), row.getString("location_id"), row.getString("location_code"),
                row.getString("location_name"), row.getBoolean("frozen"), quantity(row.getBigDecimal("quantity")), row.getString("source_note"),
                row.getString("created_by_name"), utc(row, "created_at"), row.getString("confirmed_by"), row.getString("confirmed_by_name"),
                utc(row, "confirmed_at"));
    }

    private Detail detail(Opening opening) {
        return new Detail(opening, opening.status() == Status.DRAFT ? List.of() : ledger.openingMovements(opening.openingId()));
    }
}
