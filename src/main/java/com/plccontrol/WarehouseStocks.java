package com.plccontrol;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

import static com.plccontrol.WarehouseAccess.ACTOR;
import static com.plccontrol.WarehouseAccess.API_PATH;
import static com.plccontrol.WarehouseAccess.MATERIAL_SPECIFICATIONS;
import static com.plccontrol.WarehouseAccess.PRINCIPAL;
import static com.plccontrol.WarehouseAccess.STOCK_SUMMARY;
import static com.plccontrol.WarehouseLedger.*;

@RestController
@RequestMapping(API_PATH)
class WarehouseStocks {
    private final JdbcClient db;
    private final WarehouseLedger ledger;

    private record LocationInput(String code, String name, Long version, String requestId) {
        static LocationInput read(JsonNode body, boolean editing) {
            PlanDraft.requireObject(body, editing ? Set.of("name", "version", "requestId") : Set.of("code", "name", "requestId"), "");
            String code = editing ? null : PlanDraft.text(body, "code", "", 40, true).toUpperCase(Locale.ROOT);
            if (code != null && code.length() > 40) throw ApiError.field("code", "最多 40 字符");
            return new LocationInput(code, PlanDraft.text(body, "name", "", 100, true), PlanDraft.readVersion(body, editing),
                    PlanDraft.readId(body, "requestId", "", true).toString());
        }
    }

    WarehouseStocks(JdbcClient db, WarehouseLedger ledger) {
        this.db = db;
        this.ledger = ledger;
    }

    @GetMapping("/locations")
    List<Location> locations() {
        return db.sql("SELECT id AS location_id, code, name, version, frozen FROM warehouse_location ORDER BY code")
                .query(Location.class).list();
    }

    @PostMapping("/locations")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Location createLocation(@RequestAttribute(ACTOR) String actor, @RequestBody JsonNode body) {
        var input = LocationInput.read(body, false);
        ledger.lock();
        return ledger.replay(actor, "CREATE_LOCATION", "", input.requestId(), input, Location.class).orElseGet(() -> {
            String id = UUID.randomUUID().toString();
            try {
                db.sql("INSERT INTO warehouse_location(id, code, name, version) VALUES (?, ?, ?, 1)")
                        .params(id, input.code(), input.name()).update();
            } catch (DuplicateKeyException error) {
                throw new ApiError(409, "LOCATION_CODE_EXISTS", "该库位编码已存在");
            }
            return ledger.remember(actor, "CREATE_LOCATION", "", input.requestId(), input, ledger.location(id));
        });
    }

    @PutMapping("/locations/{locationId}")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Location renameLocation(@PathVariable UUID locationId, @RequestAttribute(ACTOR) String actor, @RequestBody JsonNode body) {
        var input = LocationInput.read(body, true);
        String id = locationId.toString();
        ledger.lock();
        return ledger.replay(actor, "RENAME_LOCATION", id, input.requestId(), input, Location.class).orElseGet(() -> {
            var location = ledger.location(id);
            if (location.version() != input.version()) {
                throw new ApiError(409, "VERSION_CONFLICT", "库位已更新，请刷新").with("version", location.version());
            }
            db.sql("UPDATE warehouse_location SET name = ?, version = version + 1 WHERE id = ?").params(input.name(), id).update();
            return ledger.remember(actor, "RENAME_LOCATION", id, input.requestId(), input, ledger.location(id));
        });
    }

    @GetMapping(MATERIAL_SPECIFICATIONS)
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Page<RegisteredSpecification> materialSpecs(@RequestParam(required = false) String keyword, @RequestParam(required = false) String unit,
                                                @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int size) {
        validatePage(page, size);
        return ledger.registeredSpecifications(filterText("keyword", keyword, 120), filters(null, unit, null, null, null, null), page, size);
    }

    @GetMapping(STOCK_SUMMARY)
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Page<?> summaries(@RequestAttribute(PRINCIPAL) Access.Principal principal,
                                 @RequestParam(required = false) String materialCode, @RequestParam(required = false) String unit,
                                 @RequestParam(required = false) UUID locationId, @RequestParam(required = false) String deliveryNo,
                                 @RequestParam(required = false) String specificationKey,
                                 @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int size) {
        validatePage(page, size);
        var stockFilters = filters(materialCode, unit, locationId, null, deliveryNo, specificationKey);
        if (principal.hasRole(Access.WAREHOUSE_KEEPER)) return ledger.summaries(stockFilters, page, size);
        if (locationId != null || deliveryNo != null) throw new ApiError(403, "FORBIDDEN", "车间只能查看全仓可发汇总");
        return ledger.registeredSpecifications(null, stockFilters, page, size);
    }

    @GetMapping("/stocks/details")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Page<StockDetail> details(@RequestParam(required = false) String materialCode, @RequestParam(required = false) String unit,
                              @RequestParam(required = false) UUID locationId, @RequestParam(required = false) UUID batchId,
                              @RequestParam(required = false) String deliveryNo, @RequestParam(required = false) String specificationKey,
                              @RequestParam(defaultValue = "1") int page,
                              @RequestParam(defaultValue = "20") int size) {
        validatePage(page, size);
        return ledger.details(filters(materialCode, unit, locationId, batchId, deliveryNo, specificationKey), page, size);
    }

    @GetMapping("/stock-movements")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Page<Movement> movements(@RequestParam(required = false) String materialCode, @RequestParam(required = false) String unit,
                             @RequestParam(required = false) UUID locationId, @RequestParam(required = false) UUID batchId,
                             @RequestParam(required = false) String deliveryNo, @RequestParam(required = false) String sourceType,
                             @RequestParam(required = false) UUID sourceId, @RequestParam(required = false) Instant from,
                             @RequestParam(required = false) Instant to, @RequestParam(defaultValue = "1") int page,
                             @RequestParam(defaultValue = "20") int size) {
        validatePage(page, size);
        if (from != null && to != null && from.isAfter(to)) throw ApiError.field("to", "结束时间须在开始时间之后");
        return ledger.movements(filters(materialCode, unit, locationId, batchId, deliveryNo, null),
                filterText("sourceType", sourceType, 24), id(sourceId), utc(from), utc(to), page, size);
    }

    private static Filters filters(String materialCode, String unit, UUID locationId, UUID batchId, String deliveryNo,
                                   String specificationKey) {
        return new Filters(filterText("materialCode", materialCode, 64), filterText("unit", unit, 20), id(locationId),
                id(batchId), filterText("deliveryNo", deliveryNo, 64), filterText("specificationKey", specificationKey, 1600));
    }

    private static String id(UUID id) {
        return id == null ? null : id.toString();
    }

    private static LocalDateTime utc(Instant value) {
        return value == null ? null : LocalDateTime.ofInstant(value, ZoneOffset.UTC);
    }
}
