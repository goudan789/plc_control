package com.plccontrol;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import static com.plccontrol.ContractAllocations.quantity;

@RestController
@RequestMapping(PurchaseContracts.API_PATH)
class PurchaseContracts {
    static final String API_PATH = "/api/v1/purchase/contracts";
    private static final String HEADERS = """
            SELECT c.id AS contract_id, c.number, c.supplier_id, s.code AS supplier_code, s.name AS supplier_name,
                   c.signed_on, c.status, c.version, c.activated_by, actor.username AS activated_by_name, c.activated_at
            FROM purchase_contract c JOIN purchase_supplier s ON s.id = c.supplier_id
            LEFT JOIN workshop_user actor ON actor.id = c.activated_by
            """;
    private static final String FILTER = """
            WHERE (:keyword IS NULL OR LOCATE(:keyword, c.number) > 0 OR LOCATE(:keyword, s.name) > 0)
              AND (:status IS NULL OR c.status = :status) AND (:supplier IS NULL OR c.supplier_id = :supplier)
              AND (:plan IS NULL OR EXISTS (
                SELECT 1 FROM purchase_contract_line l
                JOIN purchase_contract_allocation a ON a.contract_line_id = l.id
                JOIN purchase_plan_line p ON p.id = a.plan_line_id
                WHERE l.contract_id = c.id AND p.plan_id = :plan))
            """;

    private final JdbcClient db;
    private final ObjectMapper json;
    private final ContractAllocations allocations;
    private final ReceiptTotals receiptTotals;

    PurchaseContracts(JdbcClient db, ObjectMapper json, ContractAllocations allocations, ReceiptTotals receiptTotals) {
        this.db = db;
        this.json = json;
        this.allocations = allocations;
        this.receiptTotals = receiptTotals;
    }

    enum Status { DRAFT, ACTIVE, CLOSED }
    enum CloseType { FULFILLED, SHORT }

    record Header(String contractId, String number, String supplierId, String supplierCode, String supplierName,
                  LocalDate signedOn, Status status, long version, String activatedBy, String activatedByName, String activatedAt) {}
    record Detail(String contractId, String number, String supplierId, String supplierCode, String supplierName,
                  LocalDate signedOn, Status status, long version, String activatedBy, String activatedByName,
                  String activatedAt, List<Line> lines, List<UnitProgress> receiptProgress, List<ReceiptTotals.Batch> recentReceipts,
                  Closure closure) {
        Detail {
            if (receiptProgress == null) receiptProgress = progress(lines);
            if (recentReceipts == null) recentReceipts = List.of();
        }

        Detail(Header header, List<Line> lines, List<UnitProgress> receiptProgress) {
            this(header, lines, receiptProgress, List.of(), null);
        }

        Detail(Header header, List<Line> lines, List<UnitProgress> receiptProgress, List<ReceiptTotals.Batch> recentReceipts, Closure closure) {
            this(header.contractId(), header.number(), header.supplierId(), header.supplierCode(), header.supplierName(),
                    header.signedOn(), header.status(), header.version(), header.activatedBy(), header.activatedByName(),
                    header.activatedAt(), lines, receiptProgress, recentReceipts, closure);
        }
    }
    record Closure(CloseType type, String reason, String closedBy, String closedByName, String closedAt,
                   long requestedVersion, long resultVersion) {}
    record Page(List<Header> items, int page, int size, long total) {}
    record Product(String materialName, ContractAllocations.Specification specification) {}
    record Line(String contractLineId, String quantity, Product product, List<Allocation> allocations,
                String acceptedQuantity, String outstandingQuantity, Long acceptedCoilCount, boolean coilCountComplete) {
        Line {
            // Older activation snapshots predate receipt tracking and had zero formal receipts.
            if (acceptedQuantity == null) {
                acceptedQuantity = "0.000";
                outstandingQuantity = quantity;
                coilCountComplete = true;
            }
        }
    }
    record Allocation(String planLineId, String planId, String planNumber, String department, int planLinePosition,
                      String quantity, Integer coilCount, String availableQuantity, String acceptedQuantity) {
        Allocation {
            if (acceptedQuantity == null) acceptedQuantity = "0.000";
        }
    }
    record UnitProgress(String unit, String signedQuantity, String acceptedQuantity, String outstandingQuantity, String excessQuantity) {
        UnitProgress {
            if (excessQuantity == null) excessQuantity = "0.000";
        }
    }
    private record SavedLine(String id, BigDecimal quantity, String specification) {}
    private record SavedAllocation(String contractLineId, String planLineId, BigDecimal quantity, Integer coilCount) {}
    private record Activation(long requestedVersion, String responseSnapshot) {}
    private record SavedClosure(String actorId, String requestId, long requestedVersion, String reason, String responseSnapshot) {}
    private record CloseInput(long version, UUID requestId, String reason) {
        static CloseInput read(JsonNode body) {
            PlanDraft.requireObject(body, Set.of("version", "requestId", "reason"), "");
            return new CloseInput(PlanDraft.readVersion(body, true), PlanDraft.readId(body, "requestId", "", true),
                    PlanDraft.text(body, "reason", "", 200, false));
        }
    }

    @GetMapping
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Page list(@RequestParam(required = false) String keyword, @RequestParam(required = false) Status status,
              @RequestParam(required = false) UUID supplierId, @RequestParam(required = false) UUID planId,
              @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int size) {
        keyword = Suppliers.clean(keyword);
        if (keyword != null && keyword.length() > 120) throw ApiError.field("keyword", "关键字最多 120 字符");
        if (page < 1) throw ApiError.field("page", "页码必须大于零");
        if (size < 1 || size > 100) throw ApiError.field("size", "每页条数须为 1 到 100");
        var items = filters(HEADERS + FILTER + " ORDER BY c.signed_on DESC, c.id DESC LIMIT :size OFFSET :offset",
                keyword, status, supplierId, planId).param("size", size).param("offset", (long) (page - 1) * size)
                .query(this::mapHeader).list();
        long total = filters("SELECT COUNT(*) FROM purchase_contract c JOIN purchase_supplier s ON s.id = c.supplier_id " + FILTER,
                keyword, status, supplierId, planId).query(Long.class).single();
        return new Page(items, page, size, total);
    }

    @GetMapping("/{contractId}")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Detail get(@PathVariable UUID contractId) {
        var header = header(contractId.toString());
        var closure = header.status() == Status.CLOSED ? closure(header) : null;
        return detailedReceipts(header, closure);
    }

    Detail receiptProgress(String contractId) {
        return detail(header(contractId));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Detail create(@RequestAttribute(PurchaseAccess.ACTOR) String actor, @RequestBody JsonNode body) {
        var draft = ContractDraft.read(body, false);
        var planIds = draft.planLineIds();
        allocations.lockPlanLines(planIds);
        requireActiveSupplier(lockSupplier(draft.supplierId()));
        var products = products(draft.lines(), allocations.sources(planIds));
        String id = UUID.randomUUID().toString();
        try {
            db.sql("""
                    INSERT INTO purchase_contract(id, number, supplier_id, signed_on, status, version,
                                                  created_by, created_at, updated_by, updated_at)
                    VALUES (?, ?, ?, ?, 'DRAFT', 1, ?, UTC_TIMESTAMP(6), ?, UTC_TIMESTAMP(6))
                    """).params(id, draft.number(), draft.supplierId(), draft.signedOn(), actor, actor).update();
        } catch (DuplicateKeyException error) {
            throw duplicateNumber();
        }
        saveLines(id, draft.lines(), products);
        return detail(header(id));
    }

    @PutMapping("/{contractId}")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Detail edit(@PathVariable UUID contractId, @RequestAttribute(PurchaseAccess.ACTOR) String actor, @RequestBody JsonNode body) {
        String id = contractId.toString();
        var observed = header(id);
        if (observed.status() != Status.DRAFT) throw conflict(observed);
        var draft = ContractDraft.read(body, true);
        var currentIds = planLineIds(id);
        var lockIds = new HashSet<>(currentIds);
        lockIds.addAll(draft.planLineIds());
        allocations.lockPlanLines(lockIds);
        boolean supplierActive = lockSupplier(draft.supplierId());
        var current = lockContract(id);
        requireDraft(current, draft.version());
        if (current.version() != observed.version() || !lockIds.containsAll(planLineIds(id))) throw conflict(current);
        requireActiveSupplier(supplierActive);
        var products = products(draft.lines(), allocations.sources(draft.planLineIds()));
        var oldLines = new HashSet<>(savedLines(id).stream().map(SavedLine::id).toList());
        for (int index = 0; index < draft.lines().size(); index++) {
            String lineId = draft.lines().get(index).contractLineId();
            if (lineId != null && !oldLines.remove(lineId)) {
                throw ApiError.field("lines[" + index + "].contractLineId", "合同明细不属于当前合同或已重复填写");
            }
        }
        try {
            db.sql("""
                    UPDATE purchase_contract SET number = ?, supplier_id = ?, signed_on = ?, version = version + 1,
                        updated_by = ?, updated_at = UTC_TIMESTAMP(6) WHERE id = ?
                    """).params(draft.number(), draft.supplierId(), draft.signedOn(), actor, id).update();
        } catch (DuplicateKeyException error) {
            throw duplicateNumber();
        }
        db.sql("""
                DELETE a FROM purchase_contract_allocation a JOIN purchase_contract_line l ON l.id = a.contract_line_id
                WHERE l.contract_id = ?
                """).param(id).update();
        db.sql("DELETE FROM purchase_contract_line WHERE contract_id = ?").param(id).update();
        saveLines(id, draft.lines(), products);
        return detail(header(id));
    }

    @PostMapping("/{contractId}/activate")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Detail activate(@PathVariable UUID contractId, @RequestAttribute(PurchaseAccess.ACTOR) String actor, @RequestBody JsonNode body) {
        var input = PlanDraft.Submit.read(body);
        String id = contractId.toString();
        var observed = header(id);
        var lockedIds = planLineIds(id);
        allocations.lockPlanLines(lockedIds);
        boolean supplierActive = lockSupplier(observed.supplierId());
        var current = lockContract(id);
        String requestId = input.requestId().toString();
        var replay = db.sql("""
                SELECT requested_version, response_snapshot FROM purchase_contract_activation
                WHERE contract_id = ? AND actor_id = ? AND request_id = ?
                """).params(id, actor, requestId).query(Activation.class).optional();
        if (replay.isPresent()) {
            var result = replay.get();
            if (result.requestedVersion() != input.version()) {
                throw new ApiError(409, "IDEMPOTENCY_KEY_REUSED", "此请求号已用于另一合同版本");
            }
            return decode(result.responseSnapshot(), Detail.class);
        }
        requireDraft(current, input.version());
        if (current.version() != observed.version() || !current.supplierId().equals(observed.supplierId())
                || !lockedIds.equals(planLineIds(id))) throw conflict(current);
        requireActiveSupplier(supplierActive);
        requireCapacity(lockedIds, savedAllocations(id));
        db.sql("""
                UPDATE purchase_contract SET status = 'ACTIVE', version = version + 1, updated_by = ?,
                    updated_at = UTC_TIMESTAMP(6), activated_by = ?, activated_at = UTC_TIMESTAMP(6) WHERE id = ?
                """).params(actor, actor, id).update();
        var activated = detail(header(id));
        db.sql("""
                INSERT INTO purchase_contract_activation(contract_id, actor_id, request_id, requested_version, response_snapshot)
                VALUES (?, ?, ?, ?, ?)
                """).params(id, actor, requestId, input.version(), encode(activated)).update();
        return activated;
    }

    @PostMapping("/{contractId}/close")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Detail close(@PathVariable UUID contractId, @RequestAttribute(PurchaseAccess.ACTOR) String actor, @RequestBody JsonNode body) {
        var input = CloseInput.read(body);
        String id = contractId.toString();
        var current = lockDelivery(id);
        if (current.status() == Status.CLOSED) {
            var saved = db.sql("""
                    SELECT actor_id, request_id, requested_version, reason, response_snapshot
                    FROM purchase_contract_closure WHERE contract_id = ?
                    """).param(id).query(SavedClosure.class).single();
            if (saved.actorId().equals(actor) && saved.requestId().equals(input.requestId().toString())) {
                if (saved.requestedVersion() != input.version() || !Objects.equals(saved.reason(), input.reason())) {
                    throw new ApiError(409, "IDEMPOTENCY_KEY_REUSED", "此请求号已用于另一项合同结束操作");
                }
                return decode(saved.responseSnapshot(), Detail.class);
            }
            throw conflict(current);
        }
        if (current.version() != input.version()) throw conflict(current);
        var blocker = receiptTotals.unresolvedBatch(id);
        if (blocker.isPresent()) {
            var batch = blocker.get();
            throw new ApiError(409, "PURCHASE_CONTRACT_UNRESOLVED_RECEIPT", "请先处理磅单 " + batch.deliveryNo() + " 再结束到货")
                    .with("receiptId", batch.receiptId()).with("receiptStatus", batch.status());
        }
        var progress = detail(current).receiptProgress();
        boolean shortDelivery = progress.stream().anyMatch(unit -> new BigDecimal(unit.outstandingQuantity()).signum() > 0);
        if (shortDelivery && input.reason() == null) {
            throw ApiError.field("reason", "短量结束须填写供应商停止交付的原因");
        }
        var closedAt = db.sql("SELECT UTC_TIMESTAMP(6)").query((row, index) -> row.getObject(1, LocalDateTime.class)).single();
        var actorName = db.sql("SELECT username FROM workshop_user WHERE id = ?").param(actor).query(String.class).single();
        db.sql("""
                UPDATE purchase_contract SET status = 'CLOSED', version = version + 1, updated_by = ?, updated_at = ?
                WHERE id = ?
                """).params(actor, closedAt, id).update();
        var updated = header(id);
        var closure = new Closure(shortDelivery ? CloseType.SHORT : CloseType.FULFILLED, input.reason(), actor, actorName,
                closedAt.toInstant(ZoneOffset.UTC).toString(), input.version(), updated.version());
        var result = detailedReceipts(updated, closure);
        db.sql("""
                INSERT INTO purchase_contract_closure(contract_id, actor_id, request_id, requested_version, close_type,
                    reason, closed_at, response_snapshot) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """).params(id, actor, input.requestId().toString(), input.version(), closure.type().name(), closure.reason(),
                closedAt, encode(result)).update();
        return result;
    }

    private Detail detailedReceipts(Header header, Closure closure) {
        var data = detail(header);
        return new Detail(header, data.lines(), data.receiptProgress(), receiptTotals.recentBatches(header.contractId()), closure);
    }

    private Closure closure(Header header) {
        return db.sql("""
                SELECT h.close_type, h.reason, h.actor_id, u.username, h.closed_at, h.requested_version
                FROM purchase_contract_closure h LEFT JOIN workshop_user u ON u.id = h.actor_id
                WHERE h.contract_id = ?
                """).param(header.contractId()).query((row, index) -> new Closure(CloseType.valueOf(row.getString("close_type")),
                row.getString("reason"), row.getString("actor_id"), row.getString("username"),
                row.getObject("closed_at", LocalDateTime.class).toInstant(ZoneOffset.UTC).toString(),
                row.getLong("requested_version"), header.version())).single();
    }

    private void requireCapacity(List<String> ids, List<SavedAllocation> assigned) {
        var sources = allocations.sources(ids);
        var occupied = allocations.occupied(ids);
        var totals = new LinkedHashMap<String, BigDecimal>();
        assigned.forEach(row -> totals.merge(row.planLineId(), row.quantity(), BigDecimal::add));
        for (var entry : totals.entrySet()) {
            var source = sources.get(entry.getKey());
            if (source == null || !"APPROVED".equals(source.status())) throw unapprovedPlan();
            BigDecimal remaining = source.demand().subtract(occupied.getOrDefault(source.planLineId(), BigDecimal.ZERO));
            if (entry.getValue().compareTo(remaining) > 0) {
                throw new ApiError(409, "PURCHASE_PLAN_QUANTITY_CONFLICT", "计划 " + source.planNumber() + " 第 "
                        + source.planLinePosition() + " 行可签约余量为 " + quantity(remaining.max(BigDecimal.ZERO))
                        + " " + source.specification().unit() + "，请调整合同分配")
                        .with("planLineId", source.planLineId()).with("planNumber", source.planNumber())
                        .with("availableQuantity", quantity(remaining.max(BigDecimal.ZERO)));
            }
        }
    }

    private static List<Product> products(List<ContractDraft.Line> lines, Map<String, ContractAllocations.Source> sources) {
        var products = new ArrayList<Product>(lines.size());
        for (int index = 0; index < lines.size(); index++) {
            var assigned = lines.get(index).allocations();
            Product product = null;
            for (int position = 0; position < assigned.size(); position++) {
                var source = sources.get(assigned.get(position).planLineId());
                String field = "lines[" + index + "].allocations[" + position + "].planLineId";
                if (source == null) throw ApiError.field(field, "计划明细不存在");
                if (!"APPROVED".equals(source.status())) throw unapprovedPlan().with("fields", Map.of(field, "计划尚未通过"));
                if (product == null) {
                    product = new Product(source.materialName(), source.specification());
                } else if (!product.specification().equals(source.specification())) {
                    throw ApiError.field(field, "同一合同明细的物料规格和计量单位必须一致");
                }
            }
            products.add(product);
        }
        return products;
    }

    private void saveLines(String id, List<ContractDraft.Line> lines, List<Product> products) {
        for (int index = 0; index < lines.size(); index++) {
            var line = lines.get(index);
            String lineId = line.contractLineId() == null ? UUID.randomUUID().toString() : line.contractLineId();
            db.sql("""
                    INSERT INTO purchase_contract_line(id, contract_id, position, quantity, specification) VALUES (?, ?, ?, ?, ?)
                    """).params(lineId, id, index, line.quantity(), encode(products.get(index))).update();
            for (int position = 0; position < line.allocations().size(); position++) {
                var part = line.allocations().get(position);
                db.sql("""
                        INSERT INTO purchase_contract_allocation(contract_line_id, plan_line_id, quantity, coil_count, position)
                        VALUES (?, ?, ?, ?, ?)
                        """).params(lineId, part.planLineId(), part.quantity(), part.coilCount(), position).update();
            }
        }
    }

    Detail detail(Header header) {
        var saved = savedAllocations(header.contractId());
        var planIds = saved.stream().map(SavedAllocation::planLineId).distinct().toList();
        var sources = allocations.sources(planIds);
        var occupied = allocations.occupied(planIds);
        var acceptedShares = receiptTotals.shares(planIds);
        var acceptedLines = receiptTotals.lines(header.contractId());
        var linked = new LinkedHashMap<String, List<Allocation>>();
        for (var part : saved) {
            var source = sources.get(part.planLineId());
            var available = source.demand().subtract(occupied.getOrDefault(part.planLineId(), BigDecimal.ZERO)).max(BigDecimal.ZERO);
            linked.computeIfAbsent(part.contractLineId(), ignored -> new ArrayList<>()).add(new Allocation(
                    part.planLineId(), source.planId(), source.planNumber(), source.department(), source.planLinePosition(), quantity(part.quantity()),
                    part.coilCount(), quantity(available), quantity(acceptedShares.getOrDefault(
                            new ReceiptTotals.Share(part.contractLineId(), part.planLineId()), BigDecimal.ZERO))));
        }
        var lines = savedLines(header.contractId()).stream().map(row -> {
            var progress = acceptedLines.getOrDefault(row.id(), ReceiptTotals.Line.EMPTY);
            return new Line(row.id(), quantity(row.quantity()), decode(row.specification(), Product.class),
                    linked.getOrDefault(row.id(), List.of()), quantity(progress.quantity()),
                    quantity(row.quantity().subtract(progress.quantity()).max(BigDecimal.ZERO)),
                    progress.coilCount(), progress.coilCountComplete());
        }).toList();
        return new Detail(header, lines, progress(lines));
    }

    private static List<UnitProgress> progress(List<Line> lines) {
        record Amounts(BigDecimal signed, BigDecimal accepted, BigDecimal outstanding, BigDecimal excess) {
            Amounts plus(Amounts other) {
                return new Amounts(signed.add(other.signed), accepted.add(other.accepted),
                        outstanding.add(other.outstanding), excess.add(other.excess));
            }
        }
        var byUnit = new LinkedHashMap<String, Amounts>();
        for (var line : lines) {
            var signed = new BigDecimal(line.quantity());
            var accepted = new BigDecimal(line.acceptedQuantity());
            byUnit.merge(line.product().specification().unit(),
                    new Amounts(signed, accepted, new BigDecimal(line.outstandingQuantity()),
                            accepted.subtract(signed).max(BigDecimal.ZERO)), Amounts::plus);
        }
        return byUnit.entrySet().stream().map(entry -> new UnitProgress(entry.getKey(), quantity(entry.getValue().signed()),
                quantity(entry.getValue().accepted()), quantity(entry.getValue().outstanding()), quantity(entry.getValue().excess()))).toList();
    }

    private Header header(String id) {
        return db.sql(HEADERS + " WHERE c.id = ?").param(id).query(this::mapHeader).optional()
                .orElseThrow(() -> new ApiError(404, "NOT_FOUND", "未找到采购合同"));
    }

    private Header mapHeader(ResultSet row, int index) throws SQLException {
        var activated = row.getObject("activated_at", LocalDateTime.class);
        return new Header(row.getString("contract_id"), row.getString("number"), row.getString("supplier_id"),
                row.getString("supplier_code"), row.getString("supplier_name"), row.getObject("signed_on", LocalDate.class),
                Status.valueOf(row.getString("status")), row.getLong("version"), row.getString("activated_by"),
                row.getString("activated_by_name"),
                activated == null ? null : activated.toInstant(ZoneOffset.UTC).toString());
    }

    private Header lockContract(String id) {
        db.sql("SELECT id FROM purchase_contract WHERE id = ? FOR UPDATE").param(id).query(String.class).single();
        return header(id);
    }

    Header lockDelivery(String id) {
        var observed = header(id);
        // Active and closed contracts both have immutable plan allocations.
        if (observed.status() == Status.DRAFT) throw conflict(observed);
        allocations.lockPlanLines(planLineIds(id));
        return lockContract(id);
    }

    Header lockForReceiving(String id) {
        requireReceiving(header(id));
        var current = lockContract(id);
        requireReceiving(current);
        return current;
    }

    static void requireReceiving(Header header) {
        if (header.status() != Status.ACTIVE) throw conflict(header);
    }

    private boolean lockSupplier(String id) {
        return db.sql("SELECT active FROM purchase_supplier WHERE id = ? FOR UPDATE").param(id).query(Boolean.class).optional()
                .orElseThrow(() -> ApiError.field("supplierId", "供应商不存在"));
    }

    private List<SavedLine> savedLines(String id) {
        return db.sql("SELECT id, quantity, specification FROM purchase_contract_line WHERE contract_id = ? ORDER BY position")
                .param(id).query(SavedLine.class).list();
    }

    private List<SavedAllocation> savedAllocations(String id) {
        return db.sql("""
                SELECT a.contract_line_id, a.plan_line_id, a.quantity, a.coil_count
                FROM purchase_contract_allocation a JOIN purchase_contract_line l ON l.id = a.contract_line_id
                WHERE l.contract_id = ? ORDER BY l.position, a.position
                """).param(id).query(SavedAllocation.class).list();
    }

    private List<String> planLineIds(String id) {
        return savedAllocations(id).stream().map(SavedAllocation::planLineId).distinct().sorted().toList();
    }

    private JdbcClient.StatementSpec filters(String sql, String keyword, Status status, UUID supplierId, UUID planId) {
        return db.sql(sql).param("keyword", keyword).param("status", status == null ? null : status.name())
                .param("supplier", supplierId == null ? null : supplierId.toString()).param("plan", planId == null ? null : planId.toString());
    }

    private static void requireDraft(Header header, long version) {
        if (header.status() != Status.DRAFT || header.version() != version) throw conflict(header);
    }

    private static void requireActiveSupplier(boolean active) {
        if (!active) throw new ApiError(409, "PURCHASE_SUPPLIER_INACTIVE", "供应商已停用，不能签订新合同");
    }

    private static ApiError conflict(Header header) {
        return new ApiError(409, "PURCHASE_CONTRACT_STATE_CONFLICT", "合同状态或版本已变化，请刷新后核对")
                .with("currentVersion", header.version()).with("currentStatus", header.status());
    }

    private static ApiError unapprovedPlan() {
        return new ApiError(409, "PURCHASE_PLAN_NOT_APPROVED", "合同只能关联已通过的采购计划");
    }

    private static ApiError duplicateNumber() {
        return new ApiError(409, "CONTRACT_NUMBER_EXISTS", "合同编号已登记").with("fields", Map.of("number", "该编号已被使用"));
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Could not write purchase contract data", error);
        }
    }

    private <T> T decode(String value, Class<T> type) {
        try {
            return json.readValue(value, type);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Invalid stored purchase contract data", error);
        }
    }
}
