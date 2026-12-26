package com.plccontrol;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Component
class WarehouseLedger {
    static final String INBOUND = "PURCHASE_INBOUND";
    static final String INBOUND_REVERSAL = "INBOUND_REVERSAL";
    static final String COUNT_ADJUSTMENT = "COUNT_ADJUSTMENT";
    static final String TRANSFER = "TRANSFER";
    static final String OPENING_STOCK = "OPENING_STOCK";
    static final String MATERIAL_ISSUE = "MATERIAL_ISSUE";
    static final String MATERIAL_RETURN = "MATERIAL_RETURN";
    static final String MATERIAL_ISSUE_REVERSAL = "MATERIAL_ISSUE_REVERSAL";
    private static final String RECEIPT_AVAILABILITY = """
            LEFT JOIN purchase_receipt r ON r.id = b.receipt_id
            LEFT JOIN warehouse_receipt_preparation prep ON prep.active_receipt_id = b.receipt_id AND prep.source_version = b.source_version
            """;
    private static final String INACTIVE_SOURCE = "(b.receipt_id IS NOT NULL AND (r.status <> 'POSTED' OR r.version <> b.source_version))";
    private static final String UNAVAILABLE = "(l.frozen OR prep.id IS NOT NULL OR " + INACTIVE_SOURCE + ")";
    private static final String STOCK_JOINS = """
            JOIN warehouse_batch b ON b.id = stock.batch_id
            """ + RECEIPT_AVAILABILITY + """
                JOIN warehouse_location l ON l.id = stock.location_id
                LEFT JOIN warehouse_opening_stock opening ON opening.batch_id = b.id
            """;
    private static final String COUNT_GAIN_ORIGIN = """
                LEFT JOIN warehouse_count_extra gain ON gain.batch_id = b.id
                LEFT JOIN warehouse_count gain_count ON gain_count.id = gain.count_id
            """;
    private static final String MOVEMENT_TABLES = "FROM warehouse_stock_movement stock " + STOCK_JOINS + COUNT_GAIN_ORIGIN
            + """
                JOIN workshop_user actor ON actor.id = stock.actor_id
                LEFT JOIN warehouse_count_adjustment adjustment ON adjustment.movement_id = stock.id
                LEFT JOIN warehouse_count count_source ON stock.source_type = 'COUNT_ADJUSTMENT' AND count_source.id = stock.source_id
            """;
    private static final String SPEC_KEY = "CAST(b.specification AS CHAR CHARACTER SET utf8mb4) COLLATE utf8mb4_bin";
    private static final String FILTER = """
            WHERE (:deliveryNo IS NULL OR LOCATE(:deliveryNo, r.delivery_no) > 0)
                AND (:locationId IS NULL OR l.id = :locationId)
                AND (:batchId IS NULL OR b.id = :batchId)
                AND (:materialCode IS NULL OR LOCATE(:materialCode, b.specification->>'$.materialCode') > 0)
                AND (:unit IS NULL OR (b.specification->>'$.unit') COLLATE utf8mb4_bin = :unit)
                AND (:specificationKey IS NULL OR :specificationKey =
            """ + SPEC_KEY + ") ";
    private static final String BALANCES = """
            WITH stock AS (
                SELECT batch_id, location_id, SUM(quantity) AS balance FROM warehouse_stock_movement
                GROUP BY batch_id, location_id
            )
            """;
    private static final String STOCK_ROWS = "FROM stock " + STOCK_JOINS;
    private static final String AVAILABLE_SUM = "SUM(CASE WHEN " + UNAVAILABLE + " THEN 0 ELSE %s END)";
    private static final String SUMMARY_ROWS = "SELECT " + SPEC_KEY + """
                 AS spec_key, MIN(b.material_name) AS material_name, SUM(stock.balance) AS on_hand,
                """ + AVAILABLE_SUM.formatted("stock.balance") + """
                 AS available,
                SUM(CASE WHEN opening.id IS NULL THEN 0 ELSE stock.balance END) AS opening_quantity
            """ + STOCK_ROWS + FILTER + " GROUP BY spec_key";
    private static final String MOVEMENT_ROWS = MOVEMENT_TABLES + FILTER + """
                AND (:sourceType IS NULL OR stock.source_type = :sourceType)
                AND (:sourceId IS NULL OR stock.source_id = :sourceId)
                AND (:fromTime IS NULL OR stock.occurred_at >= :fromTime)
                AND (:toTime IS NULL OR stock.occurred_at <= :toTime)
            """;

    record Location(String locationId, String code, String name, long version, boolean frozen) {}
    record Filters(String materialCode, String unit, String locationId, String batchId, String deliveryNo, String specificationKey) {}
    record Page<T>(List<T> items, int page, int size, long total) {}
    record RegisteredSpecification(String specificationId, MaterialSpecification specification, String specificationKey, String availableQuantity) {}
    record MaterialSpecification(String materialName, String materialCode, String material, String grade, String unit,
                                 String widthMm, String thicknessMm, String widthToleranceMm, String thicknessToleranceMm) {
        MaterialSpecification(String name, ContractAllocations.Specification identity) {
            this(name, identity.materialCode(), identity.material(), identity.grade(), identity.unit(), identity.widthMm(),
                    identity.thicknessMm(), identity.widthToleranceMm(), identity.thicknessToleranceMm());
        }

        ContractAllocations.Specification identity() {
            return new ContractAllocations.Specification(materialCode, material, grade, unit, widthMm, thicknessMm,
                    widthToleranceMm, thicknessToleranceMm);
        }

        static MaterialSpecification read(JsonNode spec, String prefix) {
            PlanDraft.requireObject(spec, Set.of("materialName", "materialCode", "material", "grade", "unit", "widthMm",
                    "thicknessMm", "widthToleranceMm", "thicknessToleranceMm"), prefix);
            return new MaterialSpecification(PlanDraft.text(spec, "materialName", prefix, 120, true),
                    PlanDraft.text(spec, "materialCode", prefix, 64, true), PlanDraft.text(spec, "material", prefix, 80, false),
                    PlanDraft.text(spec, "grade", prefix, 80, false), PlanDraft.text(spec, "unit", prefix, 20, true),
                    dimension(spec, "widthMm", prefix, true), dimension(spec, "thicknessMm", prefix, true),
                    dimension(spec, "widthToleranceMm", prefix, false), dimension(spec, "thicknessToleranceMm", prefix, false));
        }

        private static String dimension(JsonNode spec, String field, String prefix, boolean positive) {
            var value = PlanDraft.decimal(spec, field, prefix, false, positive);
            return value == null ? null : quantity(value);
        }
    }
    record StockSummary(MaterialSpecification specification, String specificationKey,
                        String onHandQuantity, String availableQuantity, String openingQuantity) {}
    record StockDetail(String batchId, String receiptId, String contractLineId, Long sourceVersion, String deliveryNo,
                       String countId, String countNumber, String openingId, String sourceNote,
                       String locationId, String locationCode, String locationName, MaterialSpecification specification,
                       String onHandQuantity, String availableQuantity, boolean locationFrozen, boolean correctionPreparation,
                       boolean inactiveSource) {}
    record Movement(String movementId, String batchId, String receiptId, String contractLineId, Long sourceVersion,
                    String deliveryNo, String locationId, String locationCode, String locationName,
                    MaterialSpecification specification, String sourceType, String sourceId, String quantity,
                    String balanceAfter, String actorId, String actorName, String occurredAt, String countNumber,
                    String originCountId, String originCountNumber, String openingId, String sourceNote, String reason) {}
    private record Replay(String requestSnapshot, String responseSnapshot) {}

    private final JdbcClient db;
    private final ObjectMapper json;

    WarehouseLedger(JdbcClient db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    void lock() {
        db.sql("SELECT id FROM warehouse WHERE id = 1 FOR UPDATE").query(Integer.class).single();
    }

    boolean acceptsOpeningStock() {
        // Daily stock postings are durable, including after a later reversal.
        return !db.sql("SELECT EXISTS(SELECT 1 FROM warehouse_stock_movement WHERE source_type IN (:dailyTypes))")
                .param("dailyTypes", List.of(INBOUND, TRANSFER, COUNT_ADJUSTMENT, MATERIAL_ISSUE)).query(Boolean.class).single();
    }

    void lockReceipt(String receiptId) {
        // Inbound records reference the receipt. Take that lock before the warehouse lock, as purchase reversal does.
        db.sql("SELECT id FROM purchase_receipt WHERE id = ? FOR UPDATE").param(receiptId)
                .query(String.class).optional().orElseThrow(() -> new ApiError(404, "RECEIPT_NOT_FOUND", "找不到磅单"));
    }

    Location location(String id) {
        return db.sql("SELECT id AS location_id, code, name, version, frozen FROM warehouse_location WHERE id = ?")
                .param(id).query(Location.class).optional()
                .orElseThrow(() -> new ApiError(404, "LOCATION_NOT_FOUND", "找不到库位"));
    }

    void requireOpenLocation(String id) {
        if (location(id).frozen()) throw new ApiError(409, "LOCATION_FROZEN", "库位正在盘点").with("locationId", id);
    }

    void setLocationFrozen(String id, boolean frozen) {
        db.sql("UPDATE warehouse_location SET frozen = ?, version = version + 1 WHERE id = ?").params(frozen, id).update();
    }

    String findOrCreateBatch(String receiptId, String contractLineId, long sourceVersion, MaterialSpecification specification) {
        var existing = db.sql("""
                SELECT id FROM warehouse_batch WHERE receipt_id = ? AND contract_line_id = ? AND source_version = ?
                """).params(receiptId, contractLineId, sourceVersion).query(String.class).optional();
        if (existing.isPresent()) return existing.get();
        String id = UUID.randomUUID().toString();
        db.sql("""
                INSERT INTO warehouse_batch(id, receipt_id, contract_line_id, source_version, material_name, specification)
                VALUES (?, ?, ?, ?, ?, ?)
                """).params(id, receiptId, contractLineId, sourceVersion, specification.materialName(), write(specification.identity())).update();
        return id;
    }

    void postInbound(String inboundId, String batchId, String locationId, BigDecimal quantity, String actor) {
        appendMovement(INBOUND, inboundId, batchId, locationId, quantity, balance(batchId, locationId).add(quantity), actor);
    }

    record InboundBalance(BigDecimal available, BigDecimal shortage, BigDecimal issuedOut, boolean frozen) {}

    InboundBalance inboundBalance(Movement original) {
        var amount = new BigDecimal(original.quantity());
        var available = balance(original.batchId(), original.locationId());
        var shortage = amount.subtract(available).max(BigDecimal.ZERO);
        var issuedOut = db.sql("""
                SELECT COALESCE(-SUM(quantity), 0) FROM warehouse_stock_movement
                WHERE batch_id = ? AND source_type IN (?, ?, ?)
                """).params(original.batchId(), MATERIAL_ISSUE, MATERIAL_RETURN, MATERIAL_ISSUE_REVERSAL).query(BigDecimal.class).single();
        return new InboundBalance(available, shortage, issuedOut, location(original.locationId()).frozen());
    }

    void reverseInbound(Movement original, String actor) {
        var stock = inboundBalance(original);
        ApiError blocked = null;
        if (stock.frozen()) {
            blocked = new ApiError(409, "LOCATION_FROZEN", "原库位正在盘点，解冻后才能冲销");
        } else if (stock.issuedOut().signum() > 0) {
            blocked = new ApiError(409, "INBOUND_HAS_UNRETURNED_MATERIAL", "该批次有已领用未退回的物料");
        } else if (stock.shortage().signum() > 0) {
            blocked = new ApiError(409, "INBOUND_REVERSAL_INSUFFICIENT_STOCK", "原批次在原库位的库存不足");
        }
        if (blocked != null) throw blocked.with("contractLineId", original.contractLineId())
                .with("originalMovementId", original.movementId()).with("batchId", original.batchId())
                .with("locationId", original.locationId()).with("locationCode", original.locationCode())
                .with("requiredQuantity", original.quantity()).with("remainingQuantity", quantity(stock.available()))
                .with("shortageQuantity", quantity(stock.shortage())).with("unreturnedQuantity", quantity(stock.issuedOut()))
                .with("unit", original.specification().unit());
        var amount = new BigDecimal(original.quantity());
        appendMovement(INBOUND_REVERSAL, original.sourceId(), original.batchId(), original.locationId(),
                amount.negate(), stock.available().subtract(amount), actor);
    }

    void postTransfer(String transferId, String batchId, String fromLocationId, String toLocationId, BigDecimal amount, String actor) {
        requireOpenLocation(fromLocationId);
        requireOpenLocation(toLocationId);
        if (db.sql("SELECT id FROM warehouse_batch WHERE id = ?").param(batchId).query(String.class).optional().isEmpty()) {
            throw new ApiError(404, "BATCH_NOT_FOUND", "找不到库存批次");
        }
        var sourceBalance = balance(batchId, fromLocationId);
        if (sourceBalance.compareTo(amount) < 0) {
            throw new ApiError(409, "TRANSFER_INSUFFICIENT_STOCK", "原库位余额不足")
                    .with("locationId", fromLocationId).with("remainingQuantity", quantity(sourceBalance));
        }
        var targetBalance = balance(batchId, toLocationId).add(amount);
        if (targetBalance.precision() - targetBalance.scale() > 12) {
            throw new ApiError(409, "TRANSFER_BALANCE_LIMIT", "目标库位余额超出可记账范围").with("locationId", toLocationId);
        }
        appendMovement(TRANSFER, transferId, batchId, fromLocationId, amount.negate(), sourceBalance.subtract(amount), actor);
        appendMovement(TRANSFER, transferId, batchId, toLocationId, amount, targetBalance, actor);
    }

    String createNonPurchaseBatch(MaterialSpecification specification) {
        String id = UUID.randomUUID().toString();
        db.sql("INSERT INTO warehouse_batch(id, material_name, specification) VALUES (?, ?, ?)")
                .params(id, specification.materialName(), write(specification.identity())).update();
        return id;
    }

    void postOpeningStock(String openingId, String batchId, String locationId, BigDecimal amount, String actor) {
        appendMovement(OPENING_STOCK, openingId, batchId, locationId, amount, amount, actor);
    }

    void postCountAdjustment(String countId, String batchId, String locationId, BigDecimal book, BigDecimal actual,
                             String actor, String reason) {
        if (balance(batchId, locationId).compareTo(book) != 0) {
            throw new ApiError(409, "COUNT_STOCK_CHANGED", "该批次库存已变化，请核对盘点记录").with("batchId", batchId);
        }
        String movementId = appendMovement(COUNT_ADJUSTMENT, countId, batchId, locationId, actual.subtract(book), actual, actor);
        db.sql("INSERT INTO warehouse_count_adjustment(movement_id, reason) VALUES (?, ?)").params(movementId, reason).update();
    }

    record IssueStock(String batchId, String locationId, String locationCode, String locationName,
                      String availableQuantity, String firstStockedAt) {}

    Page<IssueStock> issueStock(MaterialSpecification spec, int page, int size) {
        String rows = """
                FROM warehouse_batch b JOIN warehouse_stock_movement m ON m.batch_id = b.id
                JOIN warehouse_location l ON l.id = m.location_id
                """ + RECEIPT_AVAILABILITY + """
                WHERE b.specification = CAST(:spec AS JSON) AND NOT
                """ + UNAVAILABLE + """
                GROUP BY b.id, l.id, l.code, l.name HAVING SUM(m.quantity) > 0
                """;
        String specJson = specificationJson(spec);
        long total = db.sql("SELECT COUNT(*) FROM (SELECT b.id " + rows + ") candidates").param("spec", specJson).query(Long.class).single();
        var items = paginate(db.sql("""
                SELECT b.id AS batch_id, l.id AS location_id, l.code, l.name, SUM(m.quantity) AS available,
                    (SELECT MIN(first_stock.occurred_at) FROM warehouse_stock_movement first_stock
                     WHERE first_stock.batch_id = b.id) AS first_stocked_at
                """ + rows + " ORDER BY first_stocked_at, b.id, l.code LIMIT :size OFFSET :offset").param("spec", specJson), page, size)
                .query((row, index) -> new IssueStock(row.getString("batch_id"), row.getString("location_id"), row.getString("code"),
                        row.getString("name"), quantity(row.getBigDecimal("available")), utc(row, "first_stocked_at"))).list();
        return new Page<>(items, page, size, total);
    }

    String postMaterialIssue(String issueId, UUID batchId, String locationId, MaterialSpecification specification, BigDecimal amount, String actor) {
        requireOpenLocation(locationId);
        var actual = registeredSpecification(batchId).orElseThrow(() -> new ApiError(404, "BATCH_NOT_FOUND", "找不到库存批次"));
        var source = db.sql("""
                SELECT prep.id IS NOT NULL AS preparing, %s AS inactive FROM warehouse_batch b
                """.formatted(INACTIVE_SOURCE) + RECEIPT_AVAILABILITY + " WHERE b.id = ?").param(batchId.toString())
                .query((row, index) -> new IssueSource(row.getBoolean("preparing"), row.getBoolean("inactive"))).single();
        if (source.preparing()) throw ReceiptCorrectionPreparations.preparing().with("batchId", batchId);
        if (source.inactive()) throw new ApiError(409, "SOURCE_VERSION_MISMATCH", "采购批次所属到货版本已失效").with("batchId", batchId);
        if (!actual.identity().equals(specification.identity())) {
            throw new ApiError(409, "ISSUE_SPECIFICATION_MISMATCH", "所选批次与领料规格或单位不符").with("batchId", batchId);
        }
        var current = balance(batchId.toString(), locationId);
        if (current.compareTo(amount) < 0) {
            throw new ApiError(409, "ISSUE_INSUFFICIENT_STOCK", "所选库位的批次可发量不足")
                    .with("remainingQuantity", quantity(current)).with("batchId", batchId).with("locationId", locationId);
        }
        return appendMovement(MATERIAL_ISSUE, issueId, batchId.toString(), locationId, amount.negate(), current.subtract(amount), actor);
    }

    private record IssueSource(boolean preparing, boolean inactive) {}

    String postMaterialReturn(String returnId, String batchId, String locationId, BigDecimal amount, String actor) {
        return restoreIssuedStock(MATERIAL_RETURN, returnId, batchId, locationId, amount, actor);
    }

    String reverseMaterialIssue(String correctionId, String batchId, String locationId, BigDecimal amount, String actor) {
        return restoreIssuedStock(MATERIAL_ISSUE_REVERSAL, correctionId, batchId, locationId, amount, actor);
    }

    private String restoreIssuedStock(String sourceType, String sourceId, String batchId, String locationId, BigDecimal amount, String actor) {
        requireOpenLocation(locationId);
        var updated = balance(batchId, locationId).add(amount);
        if (updated.precision() - updated.scale() > 12) {
            throw new ApiError(409, "RETURN_BALANCE_LIMIT", "原库位余额超出可记账范围").with("locationId", locationId);
        }
        return appendMovement(sourceType, sourceId, batchId, locationId, amount, updated, actor);
    }

    private BigDecimal balance(String batchId, String locationId) {
        return db.sql("""
                SELECT COALESCE(SUM(quantity), 0) FROM warehouse_stock_movement WHERE batch_id = ? AND location_id = ?
                """).params(batchId, locationId).query(BigDecimal.class).single();
    }

    private String appendMovement(String sourceType, String sourceId, String batchId, String locationId, BigDecimal quantity,
                                  BigDecimal balanceAfter, String actor) {
        String movementId = UUID.randomUUID().toString();
        db.sql("""
                INSERT INTO warehouse_stock_movement(id, batch_id, location_id, source_type, source_id, quantity,
                    balance_after, actor_id, occurred_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, UTC_TIMESTAMP(6))
                """).params(movementId, batchId, locationId, sourceType, sourceId, quantity, balanceAfter, actor).update();
        return movementId;
    }

    Page<StockSummary> summaries(Filters filters, int page, int size) {
        var total = stockQuery(BALANCES + "SELECT COUNT(*) FROM (" + SUMMARY_ROWS + ") summary_rows", filters)
                .query(Long.class).single();
        var items = paginate(stockQuery(BALANCES + SUMMARY_ROWS + " ORDER BY spec_key", filters), page, size)
                .query((row, index) -> new StockSummary(specification(row, "spec_key"), row.getString("spec_key"),
                        quantity(row.getBigDecimal("on_hand")), quantity(row.getBigDecimal("available")),
                        quantity(row.getBigDecimal("opening_quantity")))).list();
        return new Page<>(items, page, size, total);
    }

    Page<StockDetail> details(Filters filters, int page, int size) {
        var total = stockQuery(BALANCES + "SELECT COUNT(*) " + STOCK_ROWS + FILTER, filters).query(Long.class).single();
        var items = paginate(stockQuery(BALANCES + """
                SELECT b.*, r.delivery_no, l.id AS location_id, l.code AS location_code, l.name AS location_name,
                    stock.balance, l.frozen, gain_count.id AS count_id, gain_count.number AS count_number,
                    opening.id AS opening_id, opening.source_note, prep.id IS NOT NULL AS preparing,
                    %s AS inactive_source, %s AS unavailable
                """.formatted(INACTIVE_SOURCE, UNAVAILABLE) + STOCK_ROWS + COUNT_GAIN_ORIGIN + FILTER
                + " ORDER BY COALESCE(r.arrived_at, gain_count.finished_at, opening.confirmed_at) DESC, b.id, l.code",
                filters), page, size)
                .query((row, index) -> new StockDetail(row.getString("id"), row.getString("receipt_id"),
                        row.getString("contract_line_id"), row.getObject("source_version", Long.class), row.getString("delivery_no"),
                        row.getString("count_id"), row.getString("count_number"), row.getString("opening_id"), row.getString("source_note"),
                        row.getString("location_id"), row.getString("location_code"), row.getString("location_name"),
                        specification(row, "specification"),
                        quantity(row.getBigDecimal("balance")), quantity(row.getBoolean("unavailable") ? BigDecimal.ZERO : row.getBigDecimal("balance")),
                        row.getBoolean("frozen"), row.getBoolean("preparing"), row.getBoolean("inactive_source")))
                .list();
        return new Page<>(items, page, size, total);
    }

    Page<Movement> movements(Filters filters, String sourceType, String sourceId, LocalDateTime from, LocalDateTime to,
                             int page, int size) {
        var total = movementQuery("SELECT COUNT(*) " + MOVEMENT_ROWS, filters, sourceType, sourceId, from, to)
                .query(Long.class).single();
        var items = paginate(movementQuery(movementSelect() + MOVEMENT_ROWS + " ORDER BY stock.occurred_at DESC, stock.id",
                filters, sourceType, sourceId, from, to), page, size).query(this::mapMovement).list();
        return new Page<>(items, page, size, total);
    }

    List<Movement> inboundMovements(List<String> inboundIds) {
        return inboundHistory(inboundIds, List.of(INBOUND, INBOUND_REVERSAL));
    }

    List<Movement> originalInboundMovements(String inboundId) {
        return inboundHistory(List.of(inboundId), List.of(INBOUND));
    }

    private List<Movement> inboundHistory(List<String> inboundIds, List<String> sourceTypes) {
        if (inboundIds.isEmpty()) return List.of();
        return db.sql(movementSelect() + MOVEMENT_TABLES + """
                WHERE stock.source_type IN (:types) AND stock.source_id IN (:ids)
                ORDER BY stock.occurred_at, stock.source_type DESC, stock.id
                """).param("types", sourceTypes).param("ids", inboundIds).query(this::mapMovement).list();
    }

    List<Movement> countAdjustments(String countId) {
        return db.sql(movementSelect() + MOVEMENT_TABLES + """
                WHERE stock.source_type = 'COUNT_ADJUSTMENT' AND stock.source_id = ? ORDER BY stock.occurred_at, stock.id
                """).param(countId).query(this::mapMovement).list();
    }

    List<Movement> transferMovements(String transferId) {
        return db.sql(movementSelect() + MOVEMENT_TABLES + """
                WHERE stock.source_type = 'TRANSFER' AND stock.source_id = ? ORDER BY stock.quantity
                """).param(transferId).query(this::mapMovement).list();
    }

    List<Movement> openingMovements(String openingId) {
        return db.sql(movementSelect() + MOVEMENT_TABLES + """
                WHERE stock.source_type = 'OPENING_STOCK' AND stock.source_id = ?
                """).param(openingId).query(this::mapMovement).list();
    }

    private static String movementSelect() {
        return """
                SELECT stock.*, b.receipt_id, b.contract_line_id, b.source_version, b.material_name, b.specification,
                    r.delivery_no, l.code AS location_code, l.name AS location_name, actor.username,
                    count_source.number AS count_number, gain_count.id AS origin_count_id,
                    gain_count.number AS origin_count_number, opening.id AS opening_id, opening.source_note, adjustment.reason
                """;
    }

    private Movement mapMovement(ResultSet row, int index) throws SQLException {
        return new Movement(row.getString("id"), row.getString("batch_id"), row.getString("receipt_id"),
                row.getString("contract_line_id"), row.getObject("source_version", Long.class), row.getString("delivery_no"),
                row.getString("location_id"), row.getString("location_code"), row.getString("location_name"), specification(row, "specification"),
                row.getString("source_type"), row.getString("source_id"), quantity(row.getBigDecimal("quantity")),
                quantity(row.getBigDecimal("balance_after")), row.getString("actor_id"), row.getString("username"),
                utc(row, "occurred_at"), row.getString("count_number"), row.getString("origin_count_id"),
                row.getString("origin_count_number"), row.getString("opening_id"), row.getString("source_note"), row.getString("reason"));
    }

    private JdbcClient.StatementSpec movementQuery(String sql, Filters filter, String sourceType, String sourceId,
                                                   LocalDateTime from, LocalDateTime to) {
        return stockQuery(sql, filter).param("sourceType", sourceType).param("sourceId", sourceId)
                .param("fromTime", from).param("toTime", to);
    }

    MaterialSpecification specification(ResultSet row, String column) throws SQLException {
        return new MaterialSpecification(row.getString("material_name"), read(row.getString(column), ContractAllocations.Specification.class));
    }

    Page<RegisteredSpecification> registeredSpecifications(String keyword, Filters filter, int page, int size) {
        String candidates = """
                SELECT MIN(b.id) AS specification_id,
                """ + SPEC_KEY + """
                 AS spec_key FROM warehouse_batch b
                WHERE (:keyword IS NULL OR LOCATE(:keyword, b.material_name) > 0
                    OR LOCATE(:keyword, b.specification->>'$.materialCode') > 0)
                    AND (:materialCode IS NULL OR LOCATE(:materialCode, b.specification->>'$.materialCode') > 0)
                    AND (:unit IS NULL OR (b.specification->>'$.unit') COLLATE utf8mb4_bin = :unit)
                    AND (:specificationKey IS NULL OR :specificationKey =
                """ + SPEC_KEY + ") GROUP BY spec_key";
        long total = specificationQuery("SELECT COUNT(*) FROM (" + candidates + ") candidates", keyword, filter)
                .query(Long.class).single();
        String inventory = "WITH candidates AS (" + candidates + "), " + """
                selection AS (
                    SELECT b.id, b.material_name, b.specification, candidates.spec_key
                    FROM candidates JOIN warehouse_batch b ON b.id = candidates.specification_id
                    ORDER BY b.material_name, b.id LIMIT :size OFFSET :offset
                ), availability AS (
                    SELECT selection.id,
                """ + AVAILABLE_SUM.formatted("m.quantity") + """
                     AS quantity
                    FROM selection JOIN warehouse_batch b ON selection.spec_key =
                """ + SPEC_KEY + """
                    JOIN warehouse_stock_movement m ON m.batch_id = b.id
                    JOIN warehouse_location l ON l.id = m.location_id
                """ + RECEIPT_AVAILABILITY + """
                    GROUP BY selection.id
                )
                SELECT selection.*, COALESCE(a.quantity, 0) AS available
                FROM selection LEFT JOIN availability a ON a.id = selection.id
                ORDER BY selection.material_name, selection.id
                """;
        var items = paginate(specificationQuery(inventory, keyword, filter), page, size)
                .query((row, index) -> new RegisteredSpecification(row.getString("id"), specification(row, "specification"),
                        row.getString("spec_key"), quantity(row.getBigDecimal("available")))).list();
        return new Page<>(items, page, size, total);
    }

    private JdbcClient.StatementSpec specificationQuery(String sql, String keyword, Filters filter) {
        return db.sql(sql).param("keyword", keyword).param("materialCode", filter.materialCode())
                .param("unit", filter.unit()).param("specificationKey", filter.specificationKey());
    }

    Optional<MaterialSpecification> registeredSpecification(UUID id) {
        return db.sql("SELECT material_name, specification FROM warehouse_batch WHERE id = ?").param(id.toString())
                .query((row, index) -> specification(row, "specification")).optional();
    }

    String specificationJson(MaterialSpecification specification) {
        return write(specification.identity());
    }

    private JdbcClient.StatementSpec stockQuery(String sql, Filters filter) {
        return db.sql(sql).param("materialCode", filter.materialCode()).param("unit", filter.unit())
                .param("locationId", filter.locationId()).param("batchId", filter.batchId()).param("deliveryNo", filter.deliveryNo())
                .param("specificationKey", filter.specificationKey());
    }

    static JdbcClient.StatementSpec paginate(JdbcClient.StatementSpec query, int page, int size) {
        return query.param("size", size).param("offset", (long) (page - 1) * size);
    }

    static void validatePage(int page, int size) {
        if (page < 1) throw ApiError.field("page", "页码必须大于零");
        if (size < 1 || size > 100) throw ApiError.field("size", "每页条数须为 1 到 100");
    }

    static String filterText(String field, String value, int limit) {
        var text = Suppliers.clean(value);
        if (text != null && text.length() > limit) throw ApiError.field(field, "最多 " + limit + " 字符");
        return text;
    }

    static String quantity(BigDecimal value) {
        return ContractAllocations.quantity(value);
    }

    static String utc(ResultSet row, String column) throws SQLException {
        var value = row.getObject(column, LocalDateTime.class);
        return value == null ? null : value.toInstant(ZoneOffset.UTC).toString();
    }

    <T> Optional<T> replay(String actor, String action, String target, String requestId, Object input, Class<T> type) {
        return db.sql("""
                SELECT request_snapshot, response_snapshot FROM warehouse_action
                WHERE actor_id = ? AND action = ? AND target_id = ? AND request_id = ?
                """).params(actor, action, target, requestId).query(Replay.class).optional().map(previous -> {
            if (!read(previous.requestSnapshot(), JsonNode.class).equals(read(write(input), JsonNode.class))) {
                throw new ApiError(409, "REQUEST_ID_CONFLICT", "同一请求号已有不同的操作内容");
            }
            return read(previous.responseSnapshot(), type);
        });
    }

    <T> T remember(String actor, String action, String target, String requestId, Object input, T result) {
        db.sql("""
                INSERT INTO warehouse_action(actor_id, action, target_id, request_id, request_snapshot, response_snapshot)
                VALUES (?, ?, ?, ?, ?, ?)
                """).params(actor, action, target, requestId, write(input), write(result)).update();
        return result;
    }

    <T> T read(String value, Class<T> type) {
        try {
            return json.readValue(value, type);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Invalid warehouse record", error);
        }
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Cannot serialize warehouse record", error);
        }
    }
}
