package com.plccontrol;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.plccontrol.ContractAllocations.quantity;

@RestController
class PurchaseReceipts {
    static final String API_PATH = "/api/v1/purchase/receipts";
    static final String EDIT_PATH = API_PATH + "/{receiptId}";
    static final String SUBMIT_PATH = EDIT_PATH + "/submit";
    static final String REVIEW_PATH = EDIT_PATH + "/review";
    static final String REVERSE_PATH = EDIT_PATH + "/reverse";
    static final String PREPARATION_PATH = EDIT_PATH + "/correction-preparation";
    static final String CANCEL_PREPARATION_PATH = PREPARATION_PATH + "/cancel";
    private static final String CONTRACT_RECEIPTS = PurchaseContracts.API_PATH + "/{contractId}/receipts";
    private static final String TABLES = """
            FROM purchase_receipt r JOIN purchase_contract c ON c.id = r.contract_id
                JOIN purchase_supplier s ON s.id = c.supplier_id
            """;
    private static final String HEADERS = """
            SELECT r.id, r.contract_id, c.number AS contract_number, s.name AS supplier_name,
                   r.delivery_no, r.arrived_at, r.status, r.version
            """ + TABLES;
    private static final String FILTER = """
            WHERE (:keyword IS NULL OR LOCATE(:keyword, r.delivery_no) > 0
                        OR LOCATE(:keyword, c.number) > 0 OR LOCATE(:keyword, s.name) > 0)
                AND (:contract IS NULL OR r.contract_id = :contract) AND (:status IS NULL OR r.status = :status)
            """;
    private static final String HISTORY = """
            SELECT a.*, u.username FROM purchase_receipt_action a LEFT JOIN workshop_user u ON u.id = a.actor_id
            WHERE a.receipt_id = :id
            """;

    enum Status { DRAFT, PENDING_REVIEW, NEEDS_ACTION, POSTED, PENDING_CORRECTION, RETURNED }
    enum Decision { ACCEPT, REJECT }

    record Header(String receiptId, String contractId, String contractNumber, String supplierName,
                  String deliveryNo, String arrivedAt, Status status, long version) {}
    record ListItem(String receiptId, String contractId, String contractNumber, String supplierName, String deliveryNo,
                    String arrivedAt, Status status, long version, List<ReceiptTotals.BatchQuantity> quantities) {
        ListItem(Header header, List<ReceiptTotals.BatchQuantity> quantities) {
            this(header.receiptId(), header.contractId(), header.contractNumber(), header.supplierName(),
                    header.deliveryNo(), header.arrivedAt(), header.status(), header.version(), quantities);
        }
    }
    record Page(List<ListItem> items, int page, int size, long total) {}
    record Allocation(String planLineId, String planId, String planNumber, int planLinePosition, String department,
                      String quantity) {}
    record Line(String contractLineId, String weighedQuantity, String acceptedQuantity, String returnedQuantity,
                Integer acceptedCoilCount, String returnReason, String unallocatedQuantity, List<Allocation> allocations) {}
    record Overage(String contractLineId, String planLineId, String unit, String signedQuantity, String acceptedQuantity,
                   String proposedQuantity, String projectedQuantity, String excessQuantity) {}
    record ReviewContext(long contractVersion, List<Overage> overages) {}
    record ReviewDecision(Decision decision, String reason) {}
    record Reversal(long originalVersion, String reason, long contractVersion, List<PurchaseContracts.UnitProgress> contractProgress) {}
    record Snapshot(Header receipt, List<Line> lines, ReviewContext reviewContext, ReviewDecision review,
                    boolean correction, Reversal reversal) {}
    record History(String action, String requestId, String actorId, String actorName, String occurredAt,
                   long requestedVersion, long resultVersion, Snapshot snapshot) {}
    record Detail(String receiptId, String contractId, String contractNumber, String supplierName, String deliveryNo,
                  String arrivedAt, Status status, long version, List<Line> lines, ReviewContext pendingReview,
                  Reversal lastReversal, List<History> history) {
        Detail(Snapshot data, List<History> history) {
            this(data.receipt().receiptId(), data.receipt().contractId(), data.receipt().contractNumber(),
                    data.receipt().supplierName(), data.receipt().deliveryNo(), data.receipt().arrivedAt(),
                    data.receipt().status(), data.receipt().version(), data.lines(),
                    data.receipt().status() == Status.PENDING_REVIEW ? data.reviewContext() : null,
                    history.stream().filter(entry -> entry.snapshot().reversal() != null).map(entry -> entry.snapshot().reversal())
                            .reduce((earlier, later) -> later).orElse(null), history);
        }
    }
    private record ReverseInput(long version, UUID requestId, String reason) {
        static ReverseInput read(JsonNode body) {
            PlanDraft.requireObject(body, Set.of("version", "requestId", "reason"), "");
            return new ReverseInput(PlanDraft.readVersion(body, true), PlanDraft.readId(body, "requestId", "", true),
                    PlanDraft.text(body, "reason", "", 200, true));
        }
    }
    private record PreparationInput(long version, UUID requestId, String reason, UUID preparationId) {
        static PreparationInput read(JsonNode body, boolean cancel) {
            PlanDraft.requireObject(body, cancel ? Set.of("version", "requestId", "reason", "preparationId")
                    : Set.of("version", "requestId", "reason"), "");
            return new PreparationInput(PlanDraft.readVersion(body, true), PlanDraft.readId(body, "requestId", "", true),
                    PlanDraft.text(body, "reason", "", 200, true), PlanDraft.readId(body, "preparationId", "", false));
        }
    }
    private record ReviewInput(long version, long contractVersion, UUID requestId, ReviewDecision review) {
        static ReviewInput read(JsonNode body) {
            PlanDraft.requireObject(body, Set.of("version", "contractVersion", "requestId", "decision", "reason"), "");
            var contract = body.path("contractVersion");
            if (!contract.isIntegralNumber() || !contract.canConvertToLong() || contract.longValue() < 1) {
                throw ApiError.field("contractVersion", "合同版本须为正整数");
            }
            var decision = switch (PlanDraft.text(body, "decision", "", 12, true)) {
                case "ACCEPT" -> Decision.ACCEPT;
                case "REJECT" -> Decision.REJECT;
                default -> throw ApiError.field("decision", "请选择确认入账或驳回");
            };
            var reason = PlanDraft.text(body, "reason", "", 200, true);
            return new ReviewInput(PlanDraft.readVersion(body, true), contract.longValue(),
                    PlanDraft.readId(body, "requestId", "", true), new ReviewDecision(decision, reason));
        }
    }

    private final JdbcClient db;
    private final PurchaseContracts contracts;
    private final ReceiptTotals receiptTotals;
    private final WarehouseLedger warehouse;
    private final ReceiptCorrectionPreparations preparations;
    private final PostedReceiptCache postedReceiptCache;
    private final ObjectMapper json;

    PurchaseReceipts(JdbcClient db, PurchaseContracts contracts, ReceiptTotals receiptTotals, WarehouseLedger warehouse,
                     ReceiptCorrectionPreparations preparations, PostedReceiptCache postedReceiptCache, ObjectMapper json) {
        this.db = db;
        this.contracts = contracts;
        this.receiptTotals = receiptTotals;
        this.warehouse = warehouse;
        this.preparations = preparations;
        this.postedReceiptCache = postedReceiptCache;
        this.json = json;
    }

    @GetMapping(API_PATH)
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Page list(@RequestParam(required = false) String keyword, @RequestParam(required = false) UUID contractId,
              @RequestParam(required = false) Status status, @RequestParam(defaultValue = "1") int page,
              @RequestParam(defaultValue = "20") int size) {
        keyword = Suppliers.clean(keyword);
        if (keyword != null && keyword.length() > 120) throw ApiError.field("keyword", "关键字最多 120 字符");
        if (page < 1) throw ApiError.field("page", "页码必须大于零");
        if (size < 1 || size > 100) throw ApiError.field("size", "每页条数须为 1 到 100");
        long offset = (long) (page - 1) * size;
        List<Header> items;
        long total;
        if (keyword == null) {
            String conditions = (contractId == null ? "" : " AND contract_id = :contract")
                    + (status == null ? "" : " AND status = :status");
            String receipts = " FROM purchase_receipt WHERE TRUE" + conditions;
            items = receiptPageFilter(HEADERS + """
                    JOIN (SELECT id, arrived_at
                    """ + receipts + "\n" + """
                    ORDER BY arrived_at DESC, id DESC LIMIT :size OFFSET :offset) page_rows ON page_rows.id = r.id
                    ORDER BY page_rows.arrived_at DESC, page_rows.id DESC
                    """, contractId, status).param("size", size).param("offset", offset).query(this::mapHeader).list();
            total = receiptPageFilter("SELECT COUNT(*)" + receipts, contractId, status).query(Long.class).single();
        } else {
            items = filter(HEADERS + FILTER + " ORDER BY r.arrived_at DESC, r.id DESC LIMIT :size OFFSET :offset",
                    keyword, contractId, status).param("size", size).param("offset", offset).query(this::mapHeader).list();
            total = filter("SELECT COUNT(*) " + TABLES + FILTER, keyword, contractId, status).query(Long.class).single();
        }
        var quantities = receiptTotals.batchQuantities(items.stream().map(Header::receiptId).toList());
        var rows = items.stream().map(header -> new ListItem(header, quantities.getOrDefault(header.receiptId(), List.of()))).toList();
        return new Page(rows, page, size, total);
    }

    @GetMapping(API_PATH + "/{receiptId}")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    ResponseEntity<?> get(@PathVariable UUID receiptId) {
        var current = header(receiptId.toString());
        return postedReceiptCache.read(current, () -> currentDetail(current));
    }

    private Detail currentDetail(Header current) {
        var data = snapshot(current);
        if (data.receipt().status() == Status.PENDING_REVIEW) {
            var review = reviewContext(data.lines(), contracts.receiptProgress(data.receipt().contractId()));
            data = new Snapshot(data.receipt(), data.lines(), review, null, false, null);
        }
        return detail(data);
    }

    @PostMapping(CONTRACT_RECEIPTS)
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Detail create(@PathVariable UUID contractId, @RequestAttribute(PurchaseAccess.ACTOR) String actor, @RequestBody JsonNode body) {
        var input = ReceiptDraft.read(body, false);
        String contract = contractId.toString();
        var current = contracts.lockForReceiving(contract);
        requireLinked(input.lines(), contracts.detail(current));
        String id = UUID.randomUUID().toString();
        try {
            db.sql("""
                    INSERT INTO purchase_receipt(id, contract_id, delivery_no, arrived_at, status, version,
                        created_by, created_at, updated_by, updated_at)
                    VALUES (?, ?, ?, ?, 'DRAFT', 1, ?, UTC_TIMESTAMP(6), ?, UTC_TIMESTAMP(6))
                    """).params(id, contract, input.deliveryNo(), input.arrivedAt(), actor, actor).update();
        } catch (DuplicateKeyException error) {
            throw duplicateDelivery();
        }
        saveLines(id, input.lines());
        return detail(snapshot(header(id)));
    }

    @PutMapping(EDIT_PATH)
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Detail edit(@PathVariable UUID receiptId, @RequestAttribute(PurchaseAccess.PRINCIPAL) Access.Principal principal,
                @RequestBody JsonNode body) {
        String id = receiptId.toString();
        var contract = contracts.lockForReceiving(header(id).contractId());
        var current = lockReceipt(id);
        var input = ReceiptDraft.read(body, true);
        requireEditable(current, input.version());
        boolean correction = current.status() == Status.PENDING_CORRECTION;
        requireEditingRole(principal, correction);
        if (current.status() == Status.NEEDS_ACTION) {
            requireOriginalWeighing(snapshot(current), input);
        } else if (correction) {
            requireOriginalSlip(current, input);
        }
        requireLinked(input.lines(), contracts.detail(contract));
        try {
            db.sql("""
                    UPDATE purchase_receipt SET delivery_no = ?, arrived_at = ?, version = version + 1,
                        updated_by = ?, updated_at = UTC_TIMESTAMP(6) WHERE id = ?
                    """).params(input.deliveryNo(), input.arrivedAt(), principal.userId(), id).update();
        } catch (DuplicateKeyException error) {
            throw duplicateDelivery();
        }
        db.sql("DELETE FROM purchase_receipt_line WHERE receipt_id = ?").param(id).update();
        saveLines(id, input.lines());
        return detail(snapshot(header(id)));
    }

    @PostMapping(SUBMIT_PATH)
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Detail submit(@PathVariable UUID receiptId, @RequestAttribute(PurchaseAccess.PRINCIPAL) Access.Principal principal,
                  @RequestBody JsonNode body) {
        var input = PlanDraft.Submit.read(body);
        String actor = principal.userId();
        String id = receiptId.toString();
        var contract = contracts.lockDelivery(header(id).contractId());
        var current = lockReceipt(id);
        var replay = previousAction(id, "SUBMIT", actor, input.requestId());
        if (replay.isPresent()) {
            var saved = replay.get();
            requireEditingRole(principal, saved.snapshot().correction());
            if (saved.requestedVersion() != input.version()) {
                throw requestConflict();
            }
            return detail(saved.snapshot());
        }
        PurchaseContracts.requireReceiving(contract);
        requireEditable(current, input.version());
        boolean correction = current.status() == Status.PENDING_CORRECTION;
        requireEditingRole(principal, correction);
        var data = snapshot(current);
        boolean received = validateSubmission(data.lines());
        var context = received ? reviewContext(data.lines(), contracts.detail(contract)) : null;
        boolean pending = context != null && !context.overages().isEmpty();
        Status posting = pending ? Status.PENDING_REVIEW : received ? Status.POSTED : Status.RETURNED;
        var updated = changeStatus(current, posting, actor);
        var result = new Snapshot(updated, data.lines(), pending ? context : null, null, correction, null);
        return recordAction(result, "SUBMIT", actor, input.requestId(), input.version());
    }

    @PostMapping(REVIEW_PATH)
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Detail review(@PathVariable UUID receiptId, @RequestAttribute(PurchaseAccess.ACTOR) String actor, @RequestBody JsonNode body) {
        var input = ReviewInput.read(body);
        String id = receiptId.toString();
        var contract = contracts.lockDelivery(header(id).contractId());
        var current = lockReceipt(id);
        var replay = previousAction(id, "REVIEW", actor, input.requestId());
        if (replay.isPresent()) {
            var saved = replay.get();
            if (saved.requestedVersion() != input.version() || saved.snapshot().reviewContext().contractVersion() != input.contractVersion()
                    || !input.review().equals(saved.snapshot().review())) {
                throw requestConflict();
            }
            return detail(saved.snapshot());
        }
        PurchaseContracts.requireReceiving(contract);
        requireState(current, Status.PENDING_REVIEW, input.version());
        if (contract.version() != input.contractVersion()) {
            throw new ApiError(409, "PURCHASE_RECEIPT_CONTRACT_CHANGED", "合同到货累计已变化，请刷新后重新核对")
                    .with("currentContractVersion", contract.version());
        }
        var data = snapshot(current);
        var context = reviewContext(data.lines(), contracts.detail(contract));
        boolean correction = db.sql(HISTORY + " AND a.action = 'SUBMIT' AND a.result_version = :version")
                .param("id", id).param("version", current.version()).query(this::mapHistory).single().snapshot().correction();
        Status next = input.review().decision() == Decision.ACCEPT ? Status.POSTED
                : correction ? Status.PENDING_CORRECTION : Status.NEEDS_ACTION;
        var updated = changeStatus(current, next, actor);
        return recordAction(new Snapshot(updated, data.lines(), context, input.review(), correction, null),
                "REVIEW", actor, input.requestId(), input.version());
    }

    @GetMapping(PREPARATION_PATH)
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    ReceiptCorrectionPreparations.Progress correctionPreparation(@PathVariable UUID receiptId) {
        var current = header(receiptId.toString());
        return preparations.progress(current.receiptId(), current.version());
    }

    @PostMapping(PREPARATION_PATH)
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional(isolation = Isolation.READ_COMMITTED)
    ReceiptCorrectionPreparations.Progress prepareCorrection(@PathVariable UUID receiptId, @RequestAttribute(PurchaseAccess.ACTOR) String actor,
                                                              @RequestBody JsonNode body) {
        return prepareCorrection(receiptId, actor, PreparationInput.read(body, false), false);
    }

    @PostMapping(CANCEL_PREPARATION_PATH)
    @Transactional(isolation = Isolation.READ_COMMITTED)
    ReceiptCorrectionPreparations.Progress cancelPreparation(@PathVariable UUID receiptId, @RequestAttribute(PurchaseAccess.ACTOR) String actor,
                                                            @RequestBody JsonNode body) {
        return prepareCorrection(receiptId, actor, PreparationInput.read(body, true), true);
    }

    private ReceiptCorrectionPreparations.Progress prepareCorrection(UUID receiptId, String actor, PreparationInput input, boolean cancel) {
        String id = receiptId.toString();
        String action = cancel ? "CANCEL_RECEIPT_PREPARATION" : "START_RECEIPT_PREPARATION";
        var contract = contracts.lockDelivery(header(id).contractId());
        var current = lockReceipt(id);
        warehouse.lock();
        return warehouse.replay(actor, action, id, input.requestId().toString(), input, ReceiptCorrectionPreparations.Progress.class)
                .orElseGet(() -> {
                    PurchaseContracts.requireReceiving(contract);
                    requireState(current, Status.POSTED, input.version());
                    if (cancel) preparations.cancel(id, current.version(), actor, input.reason(), input.preparationId());
                    else preparations.start(id, current.version(), actor, input.reason());
                    return warehouse.remember(actor, action, id, input.requestId().toString(), input,
                            preparations.progress(id, current.version()));
                });
    }

    @PostMapping(REVERSE_PATH)
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Detail reverse(@PathVariable UUID receiptId, @RequestAttribute(PurchaseAccess.ACTOR) String actor, @RequestBody JsonNode body) {
        var input = ReverseInput.read(body);
        String id = receiptId.toString();
        var contract = contracts.lockDelivery(header(id).contractId());
        var current = lockReceipt(id);
        var replay = previousAction(id, "REVERSE", actor, input.requestId());
        if (replay.isPresent()) {
            var saved = replay.get();
            if (saved.requestedVersion() != input.version() || !saved.snapshot().reversal().reason().equals(input.reason())) {
                throw requestConflict();
            }
            return detail(saved.snapshot());
        }
        PurchaseContracts.requireReceiving(contract);
        requireState(current, Status.POSTED, input.version());
        warehouse.lock();
        preparations.completeForPurchaseReversal(id, current.version(), actor, input.reason());
        var original = snapshot(current);
        var updated = changeStatus(current, Status.PENDING_CORRECTION, actor);
        var progress = contracts.receiptProgress(current.contractId());
        var reversal = new Reversal(current.version(), input.reason(), progress.version(), progress.receiptProgress());
        return recordAction(new Snapshot(updated, original.lines(), null, null, true, reversal),
                "REVERSE", actor, input.requestId(), input.version());
    }

    private Header changeStatus(Header current, Status next, String actor) {
        db.sql("""
                UPDATE purchase_receipt SET status = ?, version = version + 1, updated_by = ?, updated_at = UTC_TIMESTAMP(6)
                WHERE id = ?
                """).params(next.name(), actor, current.receiptId()).update();
        if ((current.status() == Status.POSTED) != (next == Status.POSTED)) {
            db.sql("""
                    UPDATE purchase_contract SET version = version + 1, updated_by = ?, updated_at = UTC_TIMESTAMP(6)
                    WHERE id = ?
                    """).params(actor, current.contractId()).update();
        }
        return header(current.receiptId());
    }

    private Optional<History> previousAction(String id, String action, String actor, UUID requestId) {
        return db.sql(HISTORY + " AND a.action = :action AND a.actor_id = :actor AND a.request_id = :request")
                .param("id", id).param("action", action).param("actor", actor).param("request", requestId.toString())
                .query(this::mapHistory).optional();
    }

    private Detail recordAction(Snapshot result, String action, String actor, UUID requestId, long requestedVersion) {
        db.sql("""
                INSERT INTO purchase_receipt_action(receipt_id, action, actor_id, request_id, requested_version,
                    result_version, occurred_at, snapshot)
                VALUES (?, ?, ?, ?, ?, ?, UTC_TIMESTAMP(6), ?)
                """).params(result.receipt().receiptId(), action, actor, requestId.toString(), requestedVersion,
                result.receipt().version(), encode(result)).update();
        return detail(result);
    }

    private static boolean validateSubmission(List<Line> lines) {
        boolean hasReceipts = false;
        for (int i = 0; i < lines.size(); i++) {
            var line = lines.get(i);
            var accepted = new BigDecimal(line.acceptedQuantity());
            var returned = new BigDecimal(line.returnedQuantity());
            String field = "lines[" + i + "].";
            if (new BigDecimal(line.weighedQuantity()).compareTo(accepted.add(returned)) != 0) {
                throw ApiError.field(field + "acceptedQuantity", "接收量与退回量之和必须等于过磅量");
            }
            if (returned.signum() > 0 && line.returnReason() == null) throw ApiError.field(field + "returnReason", "请填写退回原因");
            if (accepted.signum() == 0 && line.acceptedCoilCount() != null && line.acceptedCoilCount() > 0) {
                throw ApiError.field(field + "acceptedCoilCount", "接收量为零时实收卷数须为零或留空");
            }
            if (new BigDecimal(line.unallocatedQuantity()).signum() != 0) {
                throw ApiError.field(field + "allocations", "分配合计必须等于本批接收量");
            }
            hasReceipts |= accepted.signum() > 0;
        }
        return hasReceipts;
    }

    private static ReviewContext reviewContext(List<Line> lines, PurchaseContracts.Detail contract) {
        var options = indexLines(contract);
        var overages = new ArrayList<Overage>();
        for (var line : lines) {
            var signed = options.get(line.contractLineId());
            String unit = signed.product().specification().unit();
            addOverage(overages, line.contractLineId(), null, unit, line.acceptedQuantity(), signed.acceptedQuantity(), signed.quantity());
            var shares = signed.allocations().stream().collect(Collectors.toMap(PurchaseContracts.Allocation::planLineId, Function.identity()));
            for (var part : line.allocations()) {
                var share = shares.get(part.planLineId());
                addOverage(overages, line.contractLineId(), part.planLineId(), unit, part.quantity(),
                        share.acceptedQuantity(), share.quantity());
            }
        }
        return new ReviewContext(contract.version(), overages);
    }

    private static void addOverage(List<Overage> overages, String lineId, String planLineId, String unit,
                                   String proposed, String accepted, String signed) {
        var requested = new BigDecimal(proposed);
        var limit = new BigDecimal(signed);
        var next = new BigDecimal(accepted).add(requested);
        if (requested.signum() > 0 && next.compareTo(limit) > 0) {
            overages.add(new Overage(lineId, planLineId, unit, signed, accepted, proposed,
                    quantity(next), quantity(next.subtract(limit))));
        }
    }

    private static void requireLinked(List<ReceiptDraft.Line> lines, PurchaseContracts.Detail contract) {
        var options = indexLines(contract);
        for (int i = 0; i < lines.size(); i++) {
            var line = lines.get(i);
            var contractLine = options.get(line.contractLineId());
            String path = "lines[" + i + "].";
            if (contractLine == null) throw ApiError.field(path + "contractLineId", "请选择这份合同的明细");
            var planIds = contractLine.allocations().stream().map(PurchaseContracts.Allocation::planLineId).collect(Collectors.toSet());
            for (int j = 0; j < line.allocations().size(); j++) {
                if (!planIds.contains(line.allocations().get(j).planLineId())) {
                    throw ApiError.field(path + "allocations[" + j + "].planLineId", "该计划明细不在本条合同明细的签约分配内");
                }
            }
        }
    }

    private static void requireOriginalSlip(Header original, ReceiptDraft input) {
        if (!original.deliveryNo().equals(input.deliveryNo())) {
            throw ApiError.field("deliveryNo", "重提须沿用原磅单号");
        }
        if (!Instant.parse(original.arrivedAt()).equals(input.arrivedAt().toInstant(ZoneOffset.UTC))) {
            throw ApiError.field("arrivedAt", "重提须沿用原到货时间");
        }
    }

    private static void requireOriginalWeighing(Snapshot original, ReceiptDraft input) {
        requireOriginalSlip(original.receipt(), input);
        var weights = original.lines().stream().collect(Collectors.toMap(Line::contractLineId,
                line -> new BigDecimal(line.weighedQuantity())));
        if (weights.size() != input.lines().size()) {
            throw ApiError.field("lines", "重提须保留原磅单的全部明细");
        }
        for (int index = 0; index < input.lines().size(); index++) {
            var line = input.lines().get(index);
            var expected = weights.get(line.contractLineId());
            String field = "lines[" + index + "].";
            if (expected == null) throw ApiError.field(field + "contractLineId", "重提须沿用原磅单的合同明细");
            if (expected.compareTo(line.weighedQuantity()) != 0) {
                throw ApiError.field(field + "weighedQuantity", "重提须沿用原过磅量");
            }
        }
    }

    private static Map<String, PurchaseContracts.Line> indexLines(PurchaseContracts.Detail contract) {
        return contract.lines().stream().collect(Collectors.toMap(PurchaseContracts.Line::contractLineId, Function.identity()));
    }

    private void saveLines(String id, List<ReceiptDraft.Line> lines) {
        for (int index = 0; index < lines.size(); index++) {
            var line = lines.get(index);
            db.sql("""
                    INSERT INTO purchase_receipt_line(receipt_id, contract_line_id, position, weighed_quantity, accepted_quantity,
                        returned_quantity, accepted_coil_count, return_reason) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """).params(id, line.contractLineId(), index, line.weighedQuantity(), line.acceptedQuantity(),
                    line.returnedQuantity(), line.acceptedCoilCount(), line.returnReason()).update();
            for (int position = 0; position < line.allocations().size(); position++) {
                var part = line.allocations().get(position);
                db.sql("""
                        INSERT INTO purchase_receipt_allocation(receipt_id, contract_line_id, plan_line_id, position, quantity)
                        VALUES (?, ?, ?, ?, ?)
                        """).params(id, line.contractLineId(), part.planLineId(), position, part.quantity()).update();
            }
        }
    }

    private Snapshot snapshot(Header header) {
        var assigned = db.sql("""
                SELECT a.contract_line_id, a.plan_line_id, p.id AS plan_id, p.number AS plan_number, l.position + 1 AS plan_line_position,
                    p.department, a.quantity
                FROM purchase_receipt_allocation a JOIN purchase_plan_line l ON l.id = a.plan_line_id
                JOIN purchase_plan p ON p.id = l.plan_id WHERE a.receipt_id = ? ORDER BY a.position
                """).param(header.receiptId()).query((row, index) -> Map.entry(row.getString("contract_line_id"),
                new Allocation(row.getString("plan_line_id"), row.getString("plan_id"), row.getString("plan_number"),
                        row.getInt("plan_line_position"), row.getString("department"), row.getString("quantity")))).list();
        var byLine = assigned.stream().collect(Collectors.groupingBy(Map.Entry::getKey,
                Collectors.mapping(Map.Entry::getValue, Collectors.toList())));
        var lines = db.sql("SELECT * FROM purchase_receipt_line WHERE receipt_id = ? ORDER BY position").param(header.receiptId())
                .query((row, index) -> {
                    String lineId = row.getString("contract_line_id");
                    List<Allocation> parts = byLine.getOrDefault(lineId, List.of());
                    var distributed = parts.stream().map(part -> new BigDecimal(part.quantity())).reduce(BigDecimal.ZERO, BigDecimal::add);
                    var accepted = row.getBigDecimal("accepted_quantity");
                    return new Line(lineId, row.getString("weighed_quantity"), quantity(accepted), row.getString("returned_quantity"),
                            row.getObject("accepted_coil_count", Integer.class), row.getString("return_reason"),
                            quantity(accepted.subtract(distributed)), parts);
                }).list();
        return new Snapshot(header, lines, null, null, false, null);
    }

    private Detail detail(Snapshot data) {
        var events = db.sql(HISTORY + " AND a.result_version <= :version ORDER BY a.result_version")
                .param("id", data.receipt().receiptId()).param("version", data.receipt().version()).query(this::mapHistory).list();
        return new Detail(data, events);
    }

    Optional<Snapshot> formalHistory(String receiptId, long sourceVersion) {
        return db.sql(HISTORY + " AND a.result_version = :version")
                .param("id", receiptId).param("version", sourceVersion).query(this::mapHistory).optional()
                .map(History::snapshot).filter(snapshot -> snapshot.receipt().status() == Status.POSTED);
    }

    private Header header(String id) {
        return db.sql(HEADERS + " WHERE r.id = ?").param(id).query(this::mapHeader).optional()
                .orElseThrow(() -> new ApiError(404, "NOT_FOUND", "未找到到货批次"));
    }

    private Header lockReceipt(String id) {
        db.sql("SELECT id FROM purchase_receipt WHERE id = ? FOR UPDATE").param(id).query(String.class).single();
        return header(id);
    }

    private Header mapHeader(ResultSet row, int index) throws SQLException {
        return new Header(row.getString("id"), row.getString("contract_id"), row.getString("contract_number"),
                row.getString("supplier_name"), row.getString("delivery_no"), time(row, "arrived_at"),
                Status.valueOf(row.getString("status")), row.getLong("version"));
    }

    private History mapHistory(ResultSet row, int index) throws SQLException {
        try {
            return new History(row.getString("action"), row.getString("request_id"), row.getString("actor_id"),
                    row.getString("username"), time(row, "occurred_at"), row.getLong("requested_version"),
                    row.getLong("result_version"), json.readValue(row.getString("snapshot"), Snapshot.class));
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Invalid stored receipt snapshot", error);
        }
    }

    private String encode(Snapshot data) {
        try {
            return json.writeValueAsString(data);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Could not write receipt snapshot", error);
        }
    }

    private JdbcClient.StatementSpec filter(String sql, String keyword, UUID contract, Status status) {
        return db.sql(sql).param("keyword", keyword).param("contract", contract == null ? null : contract.toString())
                .param("status", status == null ? null : status.name());
    }

    private JdbcClient.StatementSpec receiptPageFilter(String sql, UUID contract, Status status) {
        var query = db.sql(sql);
        if (contract != null) query.param("contract", contract.toString());
        if (status != null) query.param("status", status.name());
        return query;
    }

    private static String time(ResultSet row, String column) throws SQLException {
        return row.getObject(column, LocalDateTime.class).toInstant(ZoneOffset.UTC).toString();
    }

    private static void requireState(Header receipt, Status expected, long version) {
        if (receipt.status() != expected || receipt.version() != version) throw stateConflict(receipt);
    }

    private static void requireEditable(Header receipt, long version) {
        if ((receipt.status() != Status.DRAFT && receipt.status() != Status.NEEDS_ACTION
                && receipt.status() != Status.PENDING_CORRECTION) || receipt.version() != version) {
            throw stateConflict(receipt);
        }
    }

    private static void requireEditingRole(Access.Principal principal, boolean correction) {
        String role = correction ? Access.PURCHASE_BUYER : Access.PURCHASE_RECEIVER;
        if (!principal.hasRole(role)) {
            throw new ApiError(403, "FORBIDDEN", correction ? "仅采购员可维护和提交更正"
                    : "仅收货员可维护和提交常规到货");
        }
    }

    private static ApiError stateConflict(Header receipt) {
        return new ApiError(409, "PURCHASE_RECEIPT_STATE_CONFLICT", "到货批次状态或版本已变化，请刷新后核对")
                .with("currentVersion", receipt.version()).with("currentStatus", receipt.status());
    }

    private static ApiError requestConflict() {
        return new ApiError(409, "IDEMPOTENCY_KEY_REUSED", "此请求号已用于另一项到货操作");
    }

    private static ApiError duplicateDelivery() {
        return new ApiError(409, "RECEIPT_DELIVERY_NO_EXISTS", "该合同已登记此磅单号")
                .with("fields", Map.of("deliveryNo", "该合同已登记此磅单号"));
    }
}
