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
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.plccontrol.WarehouseAccess.ACTOR;
import static com.plccontrol.WarehouseAccess.API_PATH;
import static com.plccontrol.WarehouseLedger.*;

@RestController
class WarehouseInbounds {
    private static final String RECEIPT_TABLES = """
            FROM purchase_receipt r JOIN purchase_contract c ON c.id = r.contract_id
                JOIN purchase_supplier s ON s.id = c.supplier_id
                LEFT JOIN warehouse_receipt_preparation prep ON prep.active_receipt_id = r.id AND prep.source_version = r.version
            """;
    private static final String RECEIPT_SELECT = """
            SELECT r.id AS receipt_id, r.version AS source_version, r.status, r.delivery_no, r.arrived_at,
                c.number AS contract_number, c.status AS contract_status, s.name AS supplier_name,
                prep.id IS NOT NULL AS correction_preparation
            """;
    private static final String STOCKED = """
            COALESCE((SELECT SUM(m.quantity) FROM warehouse_batch b
                JOIN warehouse_stock_movement m ON m.batch_id = b.id AND m.source_type IN ('PURCHASE_INBOUND', 'INBOUND_REVERSAL')
                WHERE b.receipt_id = r.id AND b.contract_line_id = p.contract_line_id AND b.source_version = r.version), 0)
            """;
    private static final String PENDING = """
            WHERE r.status = 'POSTED'
                AND (:deliveryNo IS NULL OR LOCATE(:deliveryNo, r.delivery_no) > 0)
                AND (:contractNumber IS NULL OR LOCATE(:contractNumber, c.number) > 0)
                AND EXISTS(SELECT 1 FROM purchase_receipt_line p
                    JOIN purchase_contract_line cl ON cl.id = p.contract_line_id
                    WHERE p.receipt_id = r.id AND p.accepted_quantity > 0 AND (p.accepted_quantity >
            """ + STOCKED + """
                    OR prep.id IS NOT NULL)
                    AND (:materialCode IS NULL OR LOCATE(:materialCode, cl.specification->>'$.specification.materialCode') > 0))
            """;
    private static final String INBOUND_SELECT = """
            SELECT i.id, i.receipt_id, i.source_version, i.status, i.version, i.note, i.created_by, i.created_at,
                i.confirmed_by, i.confirmed_at, actor.username AS confirmer_name, r.delivery_no, c.number AS contract_number,
                CASE WHEN i.status = 'DRAFT' AND (r.status <> 'POSTED' OR r.version <> i.source_version) THEN 'INVALIDATED'
                    ELSE i.status END AS display_status
            FROM warehouse_inbound i JOIN purchase_receipt r ON r.id = i.receipt_id
                JOIN purchase_contract c ON c.id = r.contract_id
                LEFT JOIN workshop_user actor ON actor.id = i.confirmed_by
            """;
    private static final String TRACEABLE_INBOUNDS = " WHERE i.receipt_id = :receiptId AND i.status IN ('CONFIRMED', 'REVERSED')";

    record Receipt(String receiptId, long sourceVersion, String status, String deliveryNo, String contractNumber,
                   String contractStatus, String supplierName, String arrivedAt, boolean correctionPreparation) {}
    record ReceiptLine(String contractLineId, MaterialSpecification specification,
                       String acceptedQuantity, String inboundQuantity, String remainingQuantity) {}
    record PendingReceipt(Receipt receipt, List<ReceiptLine> lines, boolean correctionPreparation, String blockedReason) {}
    record SourceLine(String contractLineId, MaterialSpecification specification, String weighedQuantity,
                      String acceptedQuantity, String returnedQuantity) {}
    record ReceiptSource(Receipt receipt, List<SourceLine> lines) {}
    record Inbound(String inboundId, String receiptId, long sourceVersion, String status, long version, String deliveryNo,
                   String contractNumber, String note, String createdBy, String createdAt, String confirmedBy,
                   String confirmerName, String confirmedAt) {}
    record InboundLine(String contractLineId, String locationId, String locationCode, String materialName, String quantity) {}
    record Reversal(String inboundId, String reason, String actorId, String actorName, String occurredAt) {}
    record InboundDetail(Inbound inbound, List<InboundLine> lines, List<Movement> movements, List<ReceiptLine> receiptLines,
                         Reversal reversal, boolean correctionPreparation) {}

    private record Line(String contractLineId, String locationId, BigDecimal quantity) {}
    private record DraftInput(String receiptId, long sourceVersion, String requestId, Long version, String note, List<Line> lines) {
        static DraftInput read(JsonNode body, boolean editing) {
            PlanDraft.requireObject(body, editing ? Set.of("receiptId", "sourceVersion", "requestId", "version", "note", "lines")
                    : Set.of("receiptId", "sourceVersion", "requestId", "note", "lines"), "");
            var sourceVersion = body.path("sourceVersion");
            if (!sourceVersion.isIntegralNumber() || !sourceVersion.canConvertToLong() || sourceVersion.longValue() < 1) {
                throw ApiError.field("sourceVersion", "正式到货版本须为正整数");
            }
            var rows = body.path("lines");
            if (!rows.isArray() || rows.isEmpty() || rows.size() > 100) throw ApiError.field("lines", "请填写 1 到 100 条入库明细");
            var lines = new ArrayList<Line>();
            var lineLocations = new HashSet<Map.Entry<String, String>>();
            for (int i = 0; i < rows.size(); i++) {
                var row = rows.get(i);
                var prefix = "lines[" + i + "].";
                PlanDraft.requireObject(row, Set.of("contractLineId", "locationId", "quantity"), prefix);
                var contractLineId = PlanDraft.readId(row, "contractLineId", prefix, true).toString();
                var locationId = PlanDraft.readId(row, "locationId", prefix, true).toString();
                if (!lineLocations.add(Map.entry(contractLineId, locationId))) {
                    throw ApiError.field(prefix + "locationId", "同一到货明细在一个库位只需填写一行");
                }
                lines.add(new Line(contractLineId, locationId, PlanDraft.decimal(row, "quantity", prefix, true, true).setScale(3)));
            }
            return new DraftInput(PlanDraft.readId(body, "receiptId", "", true).toString(), sourceVersion.longValue(),
                    PlanDraft.readId(body, "requestId", "", true).toString(), PlanDraft.readVersion(body, editing),
                    PlanDraft.text(body, "note", "", 200, false), List.copyOf(lines));
        }
    }

    private record ConfirmInput(long version, String requestId) {
        static ConfirmInput read(JsonNode body) {
            PlanDraft.requireObject(body, Set.of("version", "requestId"), "");
            return new ConfirmInput(PlanDraft.readVersion(body, true), PlanDraft.readId(body, "requestId", "", true).toString());
        }
    }

    private record ReverseInput(long version, String requestId, String reason) {
        static ReverseInput read(JsonNode body) {
            PlanDraft.requireObject(body, Set.of("version", "requestId", "reason"), "");
            return new ReverseInput(PlanDraft.readVersion(body, true), PlanDraft.readId(body, "requestId", "", true).toString(),
                    PlanDraft.text(body, "reason", "", 500, true));
        }
    }

    private final JdbcClient db;
    private final WarehouseLedger ledger;
    private final ReceiptCorrectionPreparations preparations;
    private final PurchaseReceipts purchaseReceipts;

    WarehouseInbounds(JdbcClient db, WarehouseLedger ledger, ReceiptCorrectionPreparations preparations, PurchaseReceipts purchaseReceipts) {
        this.db = db;
        this.ledger = ledger;
        this.preparations = preparations;
        this.purchaseReceipts = purchaseReceipts;
    }

    @GetMapping(API_PATH + "/pending-receipts")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Page<Receipt> pending(@RequestParam(required = false) String deliveryNo, @RequestParam(required = false) String contractNumber,
                          @RequestParam(required = false) String materialCode, @RequestParam(defaultValue = "1") int page,
                          @RequestParam(defaultValue = "20") int size) {
        validatePage(page, size);
        var filters = new HashMap<String, Object>();
        filters.put("deliveryNo", filterText("deliveryNo", deliveryNo, 64));
        filters.put("contractNumber", filterText("contractNumber", contractNumber, 64));
        filters.put("materialCode", filterText("materialCode", materialCode, 64));
        String tables = RECEIPT_TABLES + PENDING;
        var total = db.sql("SELECT COUNT(*) " + tables).params(filters).query(Long.class).single();
        var rows = paginate(db.sql(RECEIPT_SELECT + tables + " ORDER BY r.arrived_at DESC, r.id DESC")
                .params(filters), page, size).query(this::mapReceipt).list();
        return new Page<>(rows, page, size, total);
    }

    @GetMapping(API_PATH + "/pending-receipts/{receiptId}")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    PendingReceipt pendingDetail(@PathVariable UUID receiptId) {
        return readPendingReceipt(receiptId.toString());
    }

    PendingReceipt readPendingReceipt(String receiptId) {
        var receipt = receipt(receiptId);
        var lines = "POSTED".equals(receipt.status()) ? receiptLines(receipt.receiptId()) : List.<ReceiptLine>of();
        String reason = !"POSTED".equals(receipt.status()) ? "该磅单尚无有效的正式到货版本"
                : receipt.correctionPreparation() ? "该磅单正在更正准备，暂停入库"
                : lines.stream().noneMatch(line -> new BigDecimal(line.remainingQuantity()).signum() > 0) ? "该磅单已完成入库" : null;
        return new PendingReceipt(receipt, lines, receipt.correctionPreparation(), reason);
    }

    @GetMapping(API_PATH + "/receipts/{receiptId}")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    ReceiptSource source(@PathVariable UUID receiptId, @RequestParam(required = false) Long sourceVersion) {
        var receipt = receipt(receiptId.toString());
        if (sourceVersion != null && sourceVersion < 1) throw ApiError.field("sourceVersion", "正式到货版本须为正整数");
        if (sourceVersion != null && sourceVersion != receipt.sourceVersion()) return historicalSource(receipt, sourceVersion);
        if (!"POSTED".equals(receipt.status())) throw new ApiError(404, "RECEIPT_NOT_FOUND", "找不到正式到货的磅单");
        var lines = db.sql("""
                SELECT p.contract_line_id, cl.specification->>'$.materialName' AS material_name, cl.specification->'$.specification' AS specification,
                    p.weighed_quantity, p.accepted_quantity, p.returned_quantity
                FROM purchase_receipt_line p JOIN purchase_contract_line cl ON cl.id = p.contract_line_id
                WHERE p.receipt_id = ? ORDER BY p.position
                """).param(receipt.receiptId()).query(this::mapSourceLine).list();
        return new ReceiptSource(receipt, lines);
    }

    private ReceiptSource historicalSource(Receipt receipt, long version) {
        var snapshot = purchaseReceipts.formalHistory(receipt.receiptId(), version)
                .orElseThrow(() -> new ApiError(404, "RECEIPT_NOT_FOUND", "找不到该版本的正式到货磅单"));
        var specs = db.sql("""
                SELECT cl.id, cl.specification->>'$.materialName' AS material_name, cl.specification->'$.specification' AS specification
                FROM purchase_contract_line cl WHERE cl.contract_id = ?
                """).param(snapshot.receipt().contractId()).query((row, index) ->
                Map.entry(row.getString("id"), ledger.specification(row, "specification"))).list()
                .stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
        var lines = snapshot.lines().stream().map(line -> new SourceLine(line.contractLineId(), specs.get(line.contractLineId()),
                line.weighedQuantity(), line.acceptedQuantity(), line.returnedQuantity())).toList();
        var old = snapshot.receipt();
        return new ReceiptSource(new Receipt(old.receiptId(), version, "POSTED", old.deliveryNo(), old.contractNumber(),
                receipt.contractStatus(), old.supplierName(), old.arrivedAt(), false), lines);
    }

    private SourceLine mapSourceLine(ResultSet row, int index) throws SQLException {
        return new SourceLine(row.getString("contract_line_id"), ledger.specification(row, "specification"),
                quantity(row.getBigDecimal("weighed_quantity")), quantity(row.getBigDecimal("accepted_quantity")),
                quantity(row.getBigDecimal("returned_quantity")));
    }

    @GetMapping(API_PATH + "/inbounds")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Page<Inbound> list(@RequestParam(required = false) UUID receiptId, @RequestParam(required = false) String deliveryNo,
                       @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int size) {
        validatePage(page, size);
        String predicate = " WHERE (:receiptId IS NULL OR i.receipt_id = :receiptId)"
                + " AND (:deliveryNo IS NULL OR LOCATE(:deliveryNo, r.delivery_no) > 0)";
        String id = receiptId == null ? null : receiptId.toString();
        deliveryNo = filterText("deliveryNo", deliveryNo, 64);
        long total = db.sql("""
                SELECT COUNT(*) FROM warehouse_inbound i JOIN purchase_receipt r ON r.id = i.receipt_id
                """ + predicate).param("receiptId", id).param("deliveryNo", deliveryNo).query(Long.class).single();
        var items = paginate(db.sql(INBOUND_SELECT + predicate + " ORDER BY i.created_at DESC, i.id")
                .param("receiptId", id).param("deliveryNo", deliveryNo), page, size).query(this::mapInbound).list();
        return new Page<>(items, page, size, total);
    }

    @GetMapping(WarehouseAccess.RECEIPT_TRACE)
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Page<InboundDetail> trace(@PathVariable UUID receiptId, @RequestParam(defaultValue = "1") int page,
                              @RequestParam(defaultValue = "20") int size) {
        validatePage(page, size);
        var source = receipt(receiptId.toString());
        String id = source.receiptId();
        long total = db.sql("SELECT COUNT(*) FROM warehouse_inbound i" + TRACEABLE_INBOUNDS)
                .param("receiptId", id).query(Long.class).single();
        var items = paginate(db.sql(INBOUND_SELECT + TRACEABLE_INBOUNDS + " ORDER BY i.confirmed_at DESC, i.id")
                .param("receiptId", id), page, size).query(this::mapInbound).list();
        var inboundIds = items.stream().map(Inbound::inboundId).toList();
        var movements = ledger.inboundMovements(inboundIds).stream()
                .collect(Collectors.groupingBy(Movement::sourceId));
        var reversals = reversals(inboundIds);
        var traces = items.stream().map(inbound -> new InboundDetail(inbound, List.of(),
                movements.getOrDefault(inbound.inboundId(), List.of()), List.of(), reversals.get(inbound.inboundId()),
                isPreparing(source, inbound))).toList();
        return new Page<>(traces, page, size, total);
    }

    @GetMapping(API_PATH + "/inbounds/{inboundId}")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    InboundDetail get(@PathVariable UUID inboundId) {
        return detail(inbound(inboundId.toString()));
    }

    @PostMapping(API_PATH + "/inbounds")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional(isolation = Isolation.READ_COMMITTED)
    InboundDetail create(@RequestAttribute(ACTOR) String actor, @RequestBody JsonNode body) {
        var input = DraftInput.read(body, false);
        ledger.lockReceipt(input.receiptId());
        ledger.lock();
        return ledger.replay(actor, "CREATE_INBOUND", "", input.requestId(), input, InboundDetail.class).orElseGet(() -> {
            var receiptLines = sourceLines(input.receiptId(), input.sourceVersion());
            validateLines(input.lines(), receiptLines);
            String id = UUID.randomUUID().toString();
            db.sql("""
                    INSERT INTO warehouse_inbound(id, receipt_id, source_version, status, version, note, created_by, created_at)
                    VALUES (?, ?, ?, 'DRAFT', 1, ?, ?, UTC_TIMESTAMP(6))
                    """).params(Arrays.asList(id, input.receiptId(), input.sourceVersion(), input.note(), actor)).update();
            replaceLines(id, input.lines());
            return ledger.remember(actor, "CREATE_INBOUND", "", input.requestId(), input, detail(inbound(id)));
        });
    }

    @PutMapping(API_PATH + "/inbounds/{inboundId}")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    InboundDetail update(@PathVariable UUID inboundId, @RequestAttribute(ACTOR) String actor, @RequestBody JsonNode body) {
        var input = DraftInput.read(body, true);
        String id = inboundId.toString();
        ledger.lockReceipt(inbound(id).receiptId());
        ledger.lock();
        return ledger.replay(actor, "UPDATE_INBOUND", id, input.requestId(), input, InboundDetail.class).orElseGet(() -> {
            var current = inbound(id);
            requireDraft(current, input.version());
            if (!current.receiptId().equals(input.receiptId()) || current.sourceVersion() != input.sourceVersion()) {
                throw ApiError.field("sourceVersion", "入库单须沿用原磅单及正式到货版本");
            }
            validateLines(input.lines(), sourceLines(current.receiptId(), current.sourceVersion()));
            db.sql("UPDATE warehouse_inbound SET note = ?, version = version + 1 WHERE id = ?")
                    .params(Arrays.asList(input.note(), id)).update();
            replaceLines(id, input.lines());
            return ledger.remember(actor, "UPDATE_INBOUND", id, input.requestId(), input, detail(inbound(id)));
        });
    }

    @PostMapping(API_PATH + "/inbounds/{inboundId}/confirm")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    InboundDetail confirm(@PathVariable UUID inboundId, @RequestAttribute(ACTOR) String actor, @RequestBody JsonNode body) {
        var input = ConfirmInput.read(body);
        String id = inboundId.toString();
        ledger.lockReceipt(inbound(id).receiptId());
        ledger.lock();
        return ledger.replay(actor, "CONFIRM_INBOUND", id, input.requestId(), input, InboundDetail.class).orElseGet(() -> {
            var current = inbound(id);
            requireDraft(current, input.version());
            var source = sourceLines(current.receiptId(), current.sourceVersion());
            var lines = lines(id).stream().map(line -> new Line(line.contractLineId(), line.locationId(), new BigDecimal(line.quantity()))).toList();
            validateLines(lines, source);
            validateRemaining(lines, source);
            for (var line : lines) {
                var stock = source.get(line.contractLineId());
                String batch = ledger.findOrCreateBatch(current.receiptId(), line.contractLineId(), current.sourceVersion(),
                        stock.specification());
                ledger.postInbound(id, batch, line.locationId(), line.quantity(), actor);
            }
            db.sql("""
                    UPDATE warehouse_inbound SET status = 'CONFIRMED', version = version + 1,
                        confirmed_by = ?, confirmed_at = UTC_TIMESTAMP(6) WHERE id = ?
                    """).params(actor, id).update();
            return ledger.remember(actor, "CONFIRM_INBOUND", id, input.requestId(), input, detail(inbound(id)));
        });
    }

    @PostMapping(API_PATH + "/inbounds/{inboundId}/reverse")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    InboundDetail reverse(@PathVariable UUID inboundId, @RequestAttribute(ACTOR) String actor, @RequestBody JsonNode body) {
        var input = ReverseInput.read(body);
        String id = inboundId.toString();
        ledger.lockReceipt(inbound(id).receiptId());
        ledger.lock();
        String action = "REVERSE_INBOUND";
        return ledger.replay(actor, action, id, input.requestId(), input, InboundDetail.class).orElseGet(() -> {
            var current = inbound(id);
            if (!"CONFIRMED".equals(current.status())) {
                throw new ApiError(409, "INBOUND_NOT_REVERSIBLE", "仅已入库且尚未冲销的入库单可以冲销")
                        .with("status", current.status()).with("version", current.version());
            }
            if (current.version() != input.version()) {
                throw new ApiError(409, "VERSION_CONFLICT", "入库单已更新，请刷新").with("version", current.version());
            }
            requireFormalVersion(current.receiptId(), current.sourceVersion());
            var originals = ledger.originalInboundMovements(id);
            if (originals.isEmpty()) {
                throw new ApiError(409, "INBOUND_MOVEMENTS_MISSING", "找不到原入库流水，请核对入库单");
            }
            for (var original : originals) ledger.reverseInbound(original, actor);
            db.sql("""
                    INSERT INTO warehouse_inbound_reversal(inbound_id, reason, actor_id, occurred_at)
                    VALUES (?, ?, ?, UTC_TIMESTAMP(6))
                    """).params(id, input.reason(), actor).update();
            db.sql("UPDATE warehouse_inbound SET status = 'REVERSED', version = version + 1 WHERE id = ?").param(id).update();
            preparations.markInboundReversed(current.receiptId(), current.sourceVersion());
            return ledger.remember(actor, action, id, input.requestId(), input, detail(inbound(id)));
        });
    }

    private Receipt receipt(String id) {
        return db.sql(RECEIPT_SELECT + RECEIPT_TABLES + " WHERE r.id = ?").param(id).query(this::mapReceipt).optional()
                .orElseThrow(() -> new ApiError(404, "RECEIPT_NOT_FOUND", "找不到磅单"));
    }

    private Receipt mapReceipt(ResultSet row, int index) throws SQLException {
        return new Receipt(row.getString("receipt_id"), row.getLong("source_version"), row.getString("status"),
                row.getString("delivery_no"), row.getString("contract_number"), row.getString("contract_status"),
                row.getString("supplier_name"), utc(row, "arrived_at"), row.getBoolean("correction_preparation"));
    }

    private List<ReceiptLine> receiptLines(String receiptId) {
        return db.sql("""
                SELECT p.contract_line_id, p.accepted_quantity, cl.specification->'$.specification' AS specification,
                    cl.specification->>'$.materialName' AS material_name,
                """ + STOCKED + """
                    AS inbound_quantity
                FROM purchase_receipt_line p JOIN purchase_receipt r ON r.id = p.receipt_id
                    JOIN purchase_contract_line cl ON cl.id = p.contract_line_id
                WHERE p.receipt_id = ? AND p.accepted_quantity > 0 ORDER BY p.position
                """).param(receiptId).query((row, index) -> {
            var accepted = row.getBigDecimal("accepted_quantity");
            var stocked = row.getBigDecimal("inbound_quantity");
            return new ReceiptLine(row.getString("contract_line_id"), ledger.specification(row, "specification"),
                    quantity(accepted), quantity(stocked), quantity(accepted.subtract(stocked)));
        }).list();
    }

    private Map<String, ReceiptLine> sourceLines(String receiptId, long version) {
        requireFormalVersion(receiptId, version);
        preparations.requireInboundAllowed(receiptId, version);
        return receiptLines(receiptId).stream().collect(Collectors.toMap(ReceiptLine::contractLineId, Function.identity()));
    }

    private void requireFormalVersion(String receiptId, long version) {
        var receipt = receipt(receiptId);
        if (!isFormalVersion(receipt, version)) {
            throw new ApiError(409, "SOURCE_VERSION_MISMATCH", "请选择当前有效的正式到货版本")
                    .with("sourceVersion", receipt.sourceVersion()).with("receiptStatus", receipt.status());
        }
    }

    private static boolean isFormalVersion(Receipt receipt, long version) {
        return "POSTED".equals(receipt.status()) && receipt.sourceVersion() == version;
    }

    private void validateLines(List<Line> lines, Map<String, ReceiptLine> source) {
        for (int index = 0; index < lines.size(); index++) {
            var line = lines.get(index);
            if (!source.containsKey(line.contractLineId())) {
                throw ApiError.field("lines[" + index + "].contractLineId", "此明细不属于该版本的正式接收范围");
            }
            ledger.requireOpenLocation(line.locationId());
        }
    }

    private void validateRemaining(List<Line> lines, Map<String, ReceiptLine> source) {
        var totals = new LinkedHashMap<String, BigDecimal>();
        for (var line : lines) totals.merge(line.contractLineId(), line.quantity(), BigDecimal::add);
        for (var total : totals.entrySet()) {
            var line = source.get(total.getKey());
            if (total.getValue().compareTo(new BigDecimal(line.remainingQuantity())) > 0) {
                throw new ApiError(409, "INBOUND_QUANTITY_EXCEEDED", "超出待入库余量，当前剩余 " + line.remainingQuantity()
                        + " " + line.specification().unit()).with("contractLineId", line.contractLineId())
                        .with("remainingQuantity", line.remainingQuantity());
            }
        }
    }

    private Inbound inbound(String id) {
        return db.sql(INBOUND_SELECT + " WHERE i.id = ?").param(id).query(this::mapInbound).optional()
                .orElseThrow(() -> new ApiError(404, "INBOUND_NOT_FOUND", "找不到入库单"));
    }

    private Inbound mapInbound(ResultSet row, int index) throws SQLException {
        return new Inbound(row.getString("id"), row.getString("receipt_id"), row.getLong("source_version"),
                row.getString("display_status"), row.getLong("version"), row.getString("delivery_no"), row.getString("contract_number"),
                row.getString("note"), row.getString("created_by"), utc(row, "created_at"), row.getString("confirmed_by"),
                row.getString("confirmer_name"), utc(row, "confirmed_at"));
    }

    private InboundDetail detail(Inbound inbound) {
        var receipt = receipt(inbound.receiptId());
        var ids = List.of(inbound.inboundId());
        var currentLines = isFormalVersion(receipt, inbound.sourceVersion())
                ? receiptLines(inbound.receiptId()) : List.<ReceiptLine>of();
        return new InboundDetail(inbound, lines(inbound.inboundId()), ledger.inboundMovements(ids), currentLines,
                "REVERSED".equals(inbound.status()) ? reversals(ids).get(inbound.inboundId()) : null,
                isPreparing(receipt, inbound));
    }

    private static boolean isPreparing(Receipt receipt, Inbound inbound) {
        return receipt.sourceVersion() == inbound.sourceVersion() && receipt.correctionPreparation();
    }

    private Map<String, Reversal> reversals(List<String> ids) {
        if (ids.isEmpty()) return Map.of();
        return db.sql("""
                SELECT r.inbound_id, r.reason, r.actor_id, r.occurred_at, u.username
                FROM warehouse_inbound_reversal r JOIN workshop_user u ON u.id = r.actor_id
                WHERE r.inbound_id IN (:ids)
                """).param("ids", ids).query((row, index) -> new Reversal(row.getString("inbound_id"), row.getString("reason"),
                row.getString("actor_id"), row.getString("username"), utc(row, "occurred_at"))).list()
                .stream().collect(Collectors.toMap(Reversal::inboundId, Function.identity()));
    }

    private List<InboundLine> lines(String id) {
        return db.sql("""
                SELECT line.contract_line_id, line.location_id, l.code, line.quantity, cl.specification->>'$.materialName' AS material_name
                FROM warehouse_inbound_line line JOIN warehouse_location l ON l.id = line.location_id
                    JOIN purchase_contract_line cl ON cl.id = line.contract_line_id
                WHERE line.inbound_id = ? ORDER BY line.position
                """).param(id).query((row, index) -> new InboundLine(row.getString("contract_line_id"), row.getString("location_id"),
                row.getString("code"), row.getString("material_name"), quantity(row.getBigDecimal("quantity")))).list();
    }

    private void replaceLines(String id, List<Line> lines) {
        db.sql("DELETE FROM warehouse_inbound_line WHERE inbound_id = ?").param(id).update();
        for (int position = 0; position < lines.size(); position++) {
            var line = lines.get(position);
            db.sql("""
                    INSERT INTO warehouse_inbound_line(inbound_id, position, contract_line_id, location_id, quantity)
                    VALUES (?, ?, ?, ?, ?)
                    """).params(id, position, line.contractLineId(), line.locationId(), line.quantity()).update();
        }
    }

    private static void requireDraft(Inbound inbound, long version) {
        if ("INVALIDATED".equals(inbound.status())) {
            throw new ApiError(409, "SOURCE_VERSION_MISMATCH", "旧到货版本的入库草稿已失效");
        }
        if (inbound.version() != version) {
            throw new ApiError(409, "VERSION_CONFLICT", "入库单已更新，请刷新").with("version", inbound.version());
        }
        if (!"DRAFT".equals(inbound.status())) throw new ApiError(409, "INBOUND_NOT_DRAFT", "仅入库草稿可以操作");
    }
}
