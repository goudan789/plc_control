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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static com.plccontrol.WarehouseAccess.MATERIAL_REQUESTS;
import static com.plccontrol.WarehouseAccess.PRINCIPAL;
import static com.plccontrol.WarehouseLedger.*;

@RestController
@RequestMapping(MATERIAL_REQUESTS)
class WarehouseMaterialRequests {
    private static final String FROM_REQUEST = """
            FROM warehouse_material_request r JOIN workshop_user requester ON requester.id = r.requested_by
            """;
    private static final String SELECT = "SELECT r.*, CONCAT('LL-', r.number) AS request_number, requester.username " + FROM_REQUEST;
    private static final String FILTER = """
            WHERE (:department IS NULL OR r.department = :department) AND (:status IS NULL OR r.status = :status)
              AND (:keyword IS NULL OR LOCATE(:keyword, CONCAT('LL-', r.number)) > 0 OR LOCATE(:keyword, r.purpose) > 0
                OR LOCATE(:keyword, r.production_order_no) > 0)
            """;
    private static final String RETURNED_FOR_ALLOCATION = """
            COALESCE((SELECT SUM(returned.quantity) FROM warehouse_material_return_line rl
                JOIN warehouse_stock_movement returned ON returned.id = rl.movement_id
                WHERE rl.issue_allocation_id = a.id), 0)
            """;
    private static final String CORRECTION_SCOPE = """
            EXISTS(SELECT 1 FROM warehouse_material_issue i JOIN warehouse_issue_correction c ON c.issue_id = i.id
                WHERE i.request_id = r.id %s)
            """;
    private final JdbcClient db;
    private final WarehouseLedger ledger;
    private final WarehouseRequestScope scope;

    enum Status { PENDING_ISSUE, PARTIALLY_ISSUED, STOP_PENDING, REMAINDER_CLOSED, COMPLETED, CANCELLED }

    record Request(String materialRequestId, String number, String department, String purpose, String productionOrderNo,
                   Status status, long version, boolean hasIssued, String requestedBy, String requestedByName, String requestedAt) {}
    record Line(String requestLineId, String specificationId, MaterialSpecification specification, String requestedQuantity,
                String issuedQuantity, String returnedQuantity, String netIssuedQuantity, String pendingQuantity, String closedQuantity) {}
    record History(String action, String actorId, String actorName, String reason, String occurredAt) {}
    record Detail(Request request, List<Line> lines, List<History> history, List<Issue> issues, boolean canCancel) {}
    record Issue(String issueId, String number, String actorName, String occurredAt, List<Allocation> allocations, List<MaterialReturn> returns,
                 List<IssueCorrection> corrections, boolean reversed) {
        Issue {
            // Replay snapshots written before returns existed omit this collection.
            returns = returns == null ? List.of() : returns;
            corrections = corrections == null ? List.of() : corrections;
        }
    }
    record Allocation(String allocationId, String requestLineId, String movementId, String batchId,
                      String locationId, String locationCode, String quantity, String returnedQuantity, String returnableQuantity,
                      String balanceAfter) {
        Allocation {
            returnedQuantity = returnedQuantity == null ? "0.000" : returnedQuantity;
            returnableQuantity = returnableQuantity == null ? quantity : returnableQuantity;
        }

        Allocation restoredByCorrection() {
            return new Allocation(allocationId, requestLineId, movementId, batchId, locationId, locationCode,
                    quantity, returnedQuantity, "0.000", balanceAfter);
        }
    }
    record MaterialReturn(String returnId, String number, String actorName, String occurredAt, String reason, List<ReturnLine> lines) {}
    record ReturnLine(String returnLineId, String issueAllocationId, String originalMovementId, String movementId, String batchId,
                      String locationId, String locationCode, String unit, String quantity) {}
    enum CorrectionStatus { PENDING, APPROVED, REJECTED }
    record IssueCorrection(String correctionId, CorrectionStatus status, String reason, String requestedBy, String requesterName,
                           String requestedAt, String reviewReason, String reviewedBy, String reviewerName, String reviewedAt,
                           List<CorrectionMovement> movements) {}
    record CorrectionMovement(String issueAllocationId, String originalMovementId, String movementId, String batchId,
                              String locationId, String locationCode, String unit, String quantity) {}
    record OriginalIssueAllocation(String requestLineId, String batchId, String locationId, BigDecimal returnableQuantity) {}
    private record AllocationInput(String requestLineId, UUID batchId, String locationId, BigDecimal quantity) {}
    private record IssueInput(long version, UUID requestId, List<AllocationInput> allocations) {
        static IssueInput read(JsonNode body) {
            PlanDraft.requireObject(body, Set.of("version", "requestId", "allocations"), "");
            var rows = body.path("allocations");
            if (!rows.isArray() || rows.isEmpty() || rows.size() > 100) throw ApiError.field("allocations", "请填写 1 到 100 行实际发料");
            var allocations = new ArrayList<AllocationInput>();
            for (int i = 0; i < rows.size(); i++) {
                var row = rows.get(i);
                String prefix = "allocations[" + i + "].";
                PlanDraft.requireObject(row, Set.of("requestLineId", "batchId", "locationId", "quantity"), prefix);
                allocations.add(new AllocationInput(PlanDraft.readId(row, "requestLineId", prefix, true).toString(),
                        PlanDraft.readId(row, "batchId", prefix, true), PlanDraft.readId(row, "locationId", prefix, true).toString(),
                        PlanDraft.decimal(row, "quantity", prefix, true, true).setScale(3)));
            }
            return new IssueInput(PlanDraft.readVersion(body, true), PlanDraft.readId(body, "requestId", "", true), allocations);
        }
    }
    record DepartmentOptions(List<String> departments, boolean canSubmit) {}

    private record LineInput(UUID specificationId, BigDecimal quantity) {}
    private record Input(String department, String purpose, String productionOrderNo, String requestId, List<LineInput> lines) {
        static Input read(JsonNode body) {
            PlanDraft.requireObject(body, Set.of("department", "purpose", "productionOrderNo", "requestId", "lines"), "");
            var rows = body.path("lines");
            if (!rows.isArray() || rows.isEmpty() || rows.size() > 100) {
                throw ApiError.field("lines", "请填写 1 到 100 行物料");
            }
            var lines = new ArrayList<LineInput>();
            for (int i = 0; i < rows.size(); i++) {
                String prefix = "lines[" + i + "].";
                var row = rows.get(i);
                PlanDraft.requireObject(row, Set.of("specificationId", "quantity"), prefix);
                lines.add(new LineInput(PlanDraft.readId(row, "specificationId", prefix, true),
                        PlanDraft.decimal(row, "quantity", prefix, true, true).setScale(3)));
            }
            return new Input(PlanDraft.text(body, "department", "", 120, true), PlanDraft.text(body, "purpose", "", 500, true),
                    PlanDraft.text(body, "productionOrderNo", "", 64, false), PlanDraft.readId(body, "requestId", "", true).toString(), lines);
        }
    }

    private record ReasonInput(long version, String requestId, String reason) {
        static ReasonInput read(JsonNode body) {
            PlanDraft.requireObject(body, Set.of("version", "requestId", "reason"), "");
            return new ReasonInput(PlanDraft.readVersion(body, true), PlanDraft.readId(body, "requestId", "", true).toString(),
                    PlanDraft.text(body, "reason", "", 500, true));
        }
    }

    private enum StopDecision { APPROVE, REJECT }

    private record StopReviewInput(long version, String requestId, StopDecision decision, String reason) {
        static StopReviewInput read(JsonNode body) {
            PlanDraft.requireObject(body, Set.of("version", "requestId", "decision", "reason"), "");
            var decision = switch (PlanDraft.text(body, "decision", "", 12, true)) {
                case "APPROVE" -> StopDecision.APPROVE;
                case "REJECT" -> StopDecision.REJECT;
                default -> throw ApiError.field("decision", "请选择确认结清或驳回");
            };
            return new StopReviewInput(PlanDraft.readVersion(body, true), PlanDraft.readId(body, "requestId", "", true).toString(),
                    decision, PlanDraft.text(body, "reason", "", 500, true));
        }
    }

    WarehouseMaterialRequests(JdbcClient db, WarehouseLedger ledger, WarehouseRequestScope scope) {
        this.db = db;
        this.ledger = ledger;
        this.scope = scope;
    }

    @GetMapping("/departments")
    DepartmentOptions departments(@RequestAttribute(PRINCIPAL) Access.Principal principal) {
        return new DepartmentOptions(scope.departments(reviewerOnly(principal) ? null : scope.department(principal)), maySubmit(principal));
    }

    @GetMapping
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Page<Request> list(@RequestAttribute(PRINCIPAL) Access.Principal principal,
                       @RequestParam(required = false) String department, @RequestParam(required = false) Status status,
                       @RequestParam(defaultValue = "false") boolean pendingCorrection,
                       @RequestParam(required = false) String keyword, @RequestParam(defaultValue = "1") int page,
                       @RequestParam(defaultValue = "20") int size) {
        validatePage(page, size);
        boolean reviewer = reviewerOnly(principal);
        if (pendingCorrection && !principal.hasRole(Access.ISSUE_CORRECTION_REVIEWER) && !principal.hasRole(Access.WAREHOUSE_KEEPER)) {
            throw new ApiError(403, "FORBIDDEN", "需要发料更正查询权限");
        }
        String ownDepartment = reviewer ? null : scope.department(principal);
        String filterDepartment = filterText("department", department, 120);
        if (ownDepartment != null && filterDepartment != null && !ownDepartment.equals(filterDepartment)) {
            throw new ApiError(403, "FORBIDDEN", "只能查询本人所属车间的领料单");
        }
        String effectiveDepartment = ownDepartment == null ? filterDepartment : ownDepartment;
        String search = filterText("keyword", keyword, 120);
        String filters = FILTER;
        if (reviewer || pendingCorrection) filters += " AND " + CORRECTION_SCOPE.formatted(pendingCorrection ? "AND c.status = 'PENDING'" : "");
        long total = listQuery("SELECT COUNT(*) " + FROM_REQUEST + filters, effectiveDepartment, status, search).query(Long.class).single();
        var items = paginate(listQuery(SELECT + filters + " ORDER BY r.requested_at DESC, r.id DESC", effectiveDepartment, status, search),
                page, size).query(this::mapRequest).list();
        return new Page<>(items, page, size, total);
    }

    @GetMapping("/{materialRequestId}")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Detail get(@RequestAttribute(PRINCIPAL) Access.Principal principal, @PathVariable UUID materialRequestId) {
        if (reviewerOnly(principal)) {
            var request = db.sql(SELECT + " WHERE r.id = ? AND " + CORRECTION_SCOPE.formatted(""))
                    .param(materialRequestId.toString()).query(this::mapRequest).optional()
                    .orElseThrow(() -> new ApiError(404, "MATERIAL_REQUEST_NOT_FOUND", "找不到待处理的领料单"));
            return correctionReviewDetail(detail(request, principal.userId()), principal);
        }
        return detail(find(materialRequestId.toString(), scope.department(principal)), principal.userId());
    }

    private static boolean reviewerOnly(Access.Principal principal) {
        return principal.hasRole(Access.ISSUE_CORRECTION_REVIEWER) && !principal.hasRole(Access.WAREHOUSE_KEEPER);
    }

    static Detail correctionReviewDetail(Detail detail, Access.Principal principal) {
        if (!reviewerOnly(principal)) return detail;
        return new Detail(detail.request(), detail.lines(), List.of(),
                detail.issues().stream().filter(issue -> !issue.corrections().isEmpty()).toList(), false);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Detail create(@RequestAttribute(PRINCIPAL) Access.Principal principal, @RequestBody JsonNode body) {
        if (!maySubmit(principal)) throw new ApiError(403, "FORBIDDEN", "车间人员或管理员可以提交领料单");
        var input = Input.read(body);
        ledger.lock();
        String department = scope.submissionDepartment(input.department(), scope.department(principal));
        String actor = principal.userId();
        return ledger.replay(actor, "SUBMIT_MATERIAL_REQUEST", "", input.requestId(), input, Detail.class).orElseGet(() -> {
            String id = UUID.randomUUID().toString();
            db.sql("""
                    INSERT INTO warehouse_material_request(id, department, purpose, production_order_no, status, version, requested_by, requested_at)
                    VALUES (?, ?, ?, ?, 'PENDING_ISSUE', 1, ?, UTC_TIMESTAMP(6))
                    """).params(id, department, input.purpose(), input.productionOrderNo(), actor).update();
            for (int i = 0; i < input.lines().size(); i++) {
                var line = input.lines().get(i);
                var specification = ledger.registeredSpecification(line.specificationId()).orElse(null);
                if (specification == null) throw ApiError.field("lines[" + i + "].specificationId", "找不到已登记的物料规格");
                db.sql("""
                        INSERT INTO warehouse_material_request_line(id, request_id, position, specification_id, material_name, specification, requested_quantity)
                        VALUES (?, ?, ?, ?, ?, ?, ?)
                        """).params(UUID.randomUUID().toString(), id, i, line.specificationId().toString(), specification.materialName(),
                        ledger.specificationJson(specification), line.quantity()).update();
            }
            appendEvent(id, "SUBMITTED", actor, null);
            return ledger.remember(actor, "SUBMIT_MATERIAL_REQUEST", "", input.requestId(), input, detail(find(id, department), actor));
        });
    }

    @PostMapping("/{materialRequestId}/cancel")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Detail cancel(@RequestAttribute(PRINCIPAL) Access.Principal principal, @PathVariable UUID materialRequestId, @RequestBody JsonNode body) {
        var input = ReasonInput.read(body);
        String id = materialRequestId.toString();
        String actor = principal.userId();
        ledger.lock();
        String department = scope.department(principal);
        var current = find(id, department);
        if (!current.requestedBy().equals(actor)) throw new ApiError(403, "FORBIDDEN", "只有原申请人可以撤单");
        return ledger.replay(actor, "CANCEL_MATERIAL_REQUEST", id, input.requestId(), input, Detail.class).orElseGet(() -> {
            requireVersion(current, input.version());
            if (!canCancel(current, actor)) throw new ApiError(409, "REQUEST_NOT_CANCELLABLE", "只有尚未发料的待发单可以撤销");
            db.sql("UPDATE warehouse_material_request SET status = 'CANCELLED', version = version + 1 WHERE id = ?").param(id).update();
            appendEvent(id, "CANCELLED", actor, input.reason());
            return ledger.remember(actor, "CANCEL_MATERIAL_REQUEST", id, input.requestId(), input, detail(find(id, department), actor));
        });
    }

    @PostMapping("/{materialRequestId}/stop")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Detail stop(@PathVariable UUID materialRequestId, @RequestAttribute(PRINCIPAL) Access.Principal principal, @RequestBody JsonNode body) {
        if (!maySubmit(principal)) throw new ApiError(403, "FORBIDDEN", "车间人员或管理员可以申请停止待发");
        var input = ReasonInput.read(body);
        String id = materialRequestId.toString();
        String actor = principal.userId();
        ledger.lock();
        String department = scope.department(principal);
        var order = find(id, department);
        return ledger.replay(actor, "REQUEST_MATERIAL_STOP", id, input.requestId(), input, Detail.class).orElseGet(() -> {
            requireVersion(order, input.version());
            if (order.status() != Status.PARTIALLY_ISSUED) {
                throw new ApiError(409, "REQUEST_STOP_NOT_ALLOWED", "只有已发过料且仍有待发量的领料单可以申请停止");
            }
            changeRequestStatus(id, Status.STOP_PENDING, "STOP_REQUESTED", actor, input.reason());
            return ledger.remember(actor, "REQUEST_MATERIAL_STOP", id, input.requestId(), input, detail(find(id, department), actor));
        });
    }

    @PostMapping("/{materialRequestId}/stop/review")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Detail reviewStop(@PathVariable UUID materialRequestId, @RequestAttribute(PRINCIPAL) Access.Principal principal, @RequestBody JsonNode body) {
        var input = StopReviewInput.read(body);
        String id = materialRequestId.toString();
        String actor = principal.userId();
        ledger.lock();
        return ledger.replay(actor, "REVIEW_MATERIAL_STOP", id, input.requestId(), input, Detail.class).orElseGet(() -> {
            var order = find(id, null);
            requireVersion(order, input.version());
            if (order.status() != Status.STOP_PENDING) {
                throw new ApiError(409, "REQUEST_STOP_NOT_PENDING", "该领料单没有待处理的停止申请");
            }
            if (input.decision() == StopDecision.APPROVE) {
                db.sql("""
                        UPDATE warehouse_material_request_line
                        SET closed_quantity = requested_quantity - issued_quantity WHERE request_id = ?
                        """).param(id).update();
                changeRequestStatus(id, Status.REMAINDER_CLOSED, "STOP_APPROVED", actor, input.reason());
            } else {
                changeRequestStatus(id, reopenedIssueStatus(order), "STOP_REJECTED", actor, input.reason());
            }
            return ledger.remember(actor, "REVIEW_MATERIAL_STOP", id, input.requestId(), input, detail(find(id, null), actor));
        });
    }

    private void changeRequestStatus(String id, Status status, String event, String actor, String reason) {
        db.sql("UPDATE warehouse_material_request SET status = ?, version = version + 1 WHERE id = ?")
                .params(status.name(), id).update();
        appendEvent(id, event, actor, reason);
    }

    @GetMapping("/{materialRequestId}/issue-stock")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Page<IssueStock> issueStock(@PathVariable UUID materialRequestId, @RequestParam UUID requestLineId,
                               @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int size) {
        validatePage(page, size);
        var order = find(materialRequestId.toString(), null);
        requireIssuable(order);
        var line = lines(order).stream().filter(item -> item.requestLineId().equals(requestLineId.toString())).findFirst()
                .orElseThrow(() -> new ApiError(404, "REQUEST_LINE_NOT_FOUND", "找不到该领料明细"));
        return ledger.issueStock(line.specification(), page, size);
    }

    @GetMapping("/issue/{issueId}")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Detail findByIssue(@PathVariable UUID issueId, @RequestAttribute(PRINCIPAL) Access.Principal principal) {
        return detail(findRequestByIssueId(issueId.toString()), principal.userId());
    }

    @GetMapping("/return/{returnId}")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Detail findByReturn(@PathVariable UUID returnId, @RequestAttribute(PRINCIPAL) Access.Principal principal) {
        String issueId = db.sql("SELECT issue_id FROM warehouse_material_return WHERE id = ?")
                .param(returnId.toString()).query(String.class).optional()
                .orElseThrow(() -> new ApiError(404, "MATERIAL_RETURN_NOT_FOUND", "找不到退料单"));
        return detail(findRequestByIssueId(issueId), principal.userId());
    }

    @GetMapping("/correction/{correctionId}")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Detail findByCorrection(@PathVariable UUID correctionId, @RequestAttribute(PRINCIPAL) Access.Principal principal) {
        String issueId = db.sql("SELECT issue_id FROM warehouse_issue_correction WHERE id = ?")
                .param(correctionId.toString()).query(String.class).optional()
                .orElseThrow(() -> new ApiError(404, "ISSUE_CORRECTION_NOT_FOUND", "找不到发料更正单"));
        return correctionReviewDetail(detail(findRequestByIssueId(issueId), principal.userId()), principal);
    }

    Request findRequestByIssueId(String issueId) {
        String requestId = db.sql("SELECT request_id FROM warehouse_material_issue WHERE id = ?")
                .param(issueId).query(String.class).optional()
                .orElseThrow(() -> new ApiError(404, "MATERIAL_ISSUE_NOT_FOUND", "找不到发料单"));
        return find(requestId, null);
    }

    Optional<OriginalIssueAllocation> findOriginalIssueAllocation(String issueId, String allocationId) {
        return db.sql("""
                SELECT a.request_line_id, issued.batch_id, issued.location_id, -issued.quantity - %s AS remaining
                FROM warehouse_material_issue_allocation a JOIN warehouse_stock_movement issued ON issued.id = a.movement_id
                WHERE a.id = ? AND a.issue_id = ?
                """.formatted(RETURNED_FOR_ALLOCATION)).params(allocationId, issueId).query((row, index) -> new OriginalIssueAllocation(
                row.getString("request_line_id"), row.getString("batch_id"), row.getString("location_id"), row.getBigDecimal("remaining"))).optional();
    }

    Detail recordReturn(Request request, Map<String, BigDecimal> returnedByRequestLine, String actor, String reason) {
        var id = request.materialRequestId();
        returnedByRequestLine.forEach((lineId, amount) ->
                db.sql("UPDATE warehouse_material_request_line SET returned_quantity = returned_quantity + ? WHERE id = ? AND request_id = ?")
                        .params(amount, lineId, id).update());
        db.sql("UPDATE warehouse_material_request SET version = version + 1 WHERE id = ?").param(id).update();
        appendEvent(id, "RETURNED", actor, reason);
        return detail(find(id, null), actor);
    }

    Issue issueForCorrection(Request request, String issueId) {
        return issues(request.materialRequestId()).stream().filter(issue -> issue.issueId().equals(issueId)).findFirst().orElseThrow();
    }

    void requireActiveIssue(String issueId) {
        boolean reversed = db.sql("""
                SELECT EXISTS(SELECT 1 FROM warehouse_issue_correction WHERE issue_id = ? AND status = 'APPROVED')
                """).param(issueId).query(Boolean.class).single();
        if (reversed) throw new ApiError(409, "MATERIAL_ISSUE_REVERSED", "原发料已冲销，不能再办理退料或更正");
    }

    Detail recordCorrection(Request request, Map<String, BigDecimal> reversedByLine, String event, String actor, String reason) {
        String id = request.materialRequestId();
        reversedByLine.forEach((lineId, amount) ->
                db.sql("UPDATE warehouse_material_request_line SET issued_quantity = issued_quantity - ? WHERE id = ? AND request_id = ?")
                        .params(amount, lineId, id).update());
        var status = reversedByLine.isEmpty() || request.status() == Status.STOP_PENDING ? request.status() : reopenedIssueStatus(request);
        changeRequestStatus(id, status, event, actor, reason);
        return detail(find(id, null), actor);
    }

    private Status reopenedIssueStatus(Request order) {
        return lines(order).stream().anyMatch(line -> new BigDecimal(line.issuedQuantity()).signum() > 0)
                ? Status.PARTIALLY_ISSUED : Status.PENDING_ISSUE;
    }

    @PostMapping("/{materialRequestId}/issues")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Detail issue(@PathVariable UUID materialRequestId, @RequestAttribute(PRINCIPAL) Access.Principal principal, @RequestBody JsonNode body) {
        var input = IssueInput.read(body);
        String id = materialRequestId.toString();
        String actor = principal.userId();
        String action = "CONFIRM_MATERIAL_ISSUE";
        ledger.lock();
        return ledger.replay(actor, action, id, input.requestId().toString(), input, Detail.class).orElseGet(() -> {
            var order = find(id, null);
            requireVersion(order, input.version());
            requireIssuable(order);
            String issueId = UUID.randomUUID().toString();
            db.sql("INSERT INTO warehouse_material_issue(id, request_id, actor_id, occurred_at) VALUES (?, ?, ?, UTC_TIMESTAMP(6))")
                    .params(issueId, id, actor).update();
            var byId = new HashMap<String, Line>();
            var remaining = new HashMap<String, BigDecimal>();
            for (var line : lines(order)) {
                byId.put(line.requestLineId(), line);
                remaining.put(line.requestLineId(), new BigDecimal(line.pendingQuantity()));
            }
            for (int i = 0; i < input.allocations().size(); i++) {
                var allocation = input.allocations().get(i);
                String lineId = allocation.requestLineId();
                var line = byId.get(lineId);
                if (line == null) throw ApiError.field("allocations[" + i + "].requestLineId", "该明细不属于当前领料单");
                var pending = remaining.get(lineId);
                if (pending.compareTo(allocation.quantity()) < 0) {
                    throw new ApiError(409, "ISSUE_EXCEEDS_PENDING", "发料数量超过该明细的待发量")
                            .with("requestLineId", lineId).with("remainingQuantity", quantity(pending));
                }
                String movementId = ledger.postMaterialIssue(issueId, allocation.batchId(), allocation.locationId(),
                        line.specification(), allocation.quantity(), actor);
                db.sql("""
                        INSERT INTO warehouse_material_issue_allocation(id, issue_id, request_line_id, movement_id, position)
                        VALUES (?, ?, ?, ?, ?)
                        """).params(UUID.randomUUID().toString(), issueId, lineId, movementId, i).update();
                db.sql("UPDATE warehouse_material_request_line SET issued_quantity = issued_quantity + ? WHERE id = ?")
                        .params(allocation.quantity(), lineId).update();
                remaining.put(lineId, pending.subtract(allocation.quantity()));
            }
            var status = remaining.values().stream().anyMatch(value -> value.signum() > 0) ? Status.PARTIALLY_ISSUED : Status.COMPLETED;
            db.sql("UPDATE warehouse_material_request SET status = ?, has_issued = TRUE, version = version + 1 WHERE id = ?")
                    .params(status.name(), id).update();
            appendEvent(id, "ISSUED", actor, null);
            return ledger.remember(actor, action, id, input.requestId().toString(), input, detail(find(id, null), actor));
        });
    }

    private static void requireIssuable(Request order) {
        if (order.status() == Status.STOP_PENDING) {
            throw new ApiError(409, "REQUEST_STOP_PENDING", "停止待发申请正在处理，发料已暂停");
        }
        if (order.status() != Status.PENDING_ISSUE && order.status() != Status.PARTIALLY_ISSUED) {
            throw new ApiError(409, "REQUEST_NOT_ISSUABLE", "此领料单没有可继续发料的余量");
        }
    }

    void requireVersion(Request order, long version) {
        if (order.version() != version) {
            var remaining = lines(order).stream()
                    .map(line -> Map.of("requestLineId", line.requestLineId(), "pendingQuantity", line.pendingQuantity())).toList();
            throw new ApiError(409, "VERSION_CONFLICT", "领料单已更新，请刷新")
                    .with("version", order.version()).with("status", order.status()).with("pendingLines", remaining);
        }
    }

    private static boolean maySubmit(Access.Principal principal) {
        return principal.hasRole(Access.WAREHOUSE_REQUESTER) || principal.hasRole("ADMIN");
    }

    private static boolean canCancel(Request request, String actor) {
        return request.status() == Status.PENDING_ISSUE && !request.hasIssued() && request.requestedBy().equals(actor);
    }

    private Request find(String id, String department) {
        return db.sql(SELECT + " WHERE r.id = :id AND (:department IS NULL OR r.department = :department)")
                .param("id", id).param("department", department).query(this::mapRequest).optional()
                .orElseThrow(() -> new ApiError(404, "MATERIAL_REQUEST_NOT_FOUND", "找不到领料单"));
    }

    private JdbcClient.StatementSpec listQuery(String sql, String department, Status status, String keyword) {
        return db.sql(sql).param("department", department).param("status", status == null ? null : status.name()).param("keyword", keyword);
    }

    private Request mapRequest(ResultSet row, int index) throws SQLException {
        return new Request(row.getString("id"), row.getString("request_number"), row.getString("department"), row.getString("purpose"),
                row.getString("production_order_no"), Status.valueOf(row.getString("status")), row.getLong("version"), row.getBoolean("has_issued"),
                row.getString("requested_by"), row.getString("username"), utc(row, "requested_at"));
    }

    private List<Line> lines(Request request) {
        return db.sql("SELECT * FROM warehouse_material_request_line WHERE request_id = ? ORDER BY position")
                .param(request.materialRequestId()).query((row, index) -> {
                    var requested = row.getBigDecimal("requested_quantity");
                    var issued = row.getBigDecimal("issued_quantity");
                    var returned = row.getBigDecimal("returned_quantity");
                    var closed = row.getBigDecimal("closed_quantity");
                    var pending = request.status() == Status.CANCELLED ? BigDecimal.ZERO : requested.subtract(issued).subtract(closed);
                    return new Line(row.getString("id"), row.getString("specification_id"), ledger.specification(row, "specification"),
                            quantity(requested), quantity(issued), quantity(returned), quantity(issued.subtract(returned)), quantity(pending), quantity(closed));
                }).list();
    }

    private Detail detail(Request request, String actor) {
        var history = db.sql("""
                SELECT e.action, e.actor_id, u.username, e.reason, e.occurred_at
                FROM warehouse_material_request_event e JOIN workshop_user u ON u.id = e.actor_id
                WHERE e.request_id = ? ORDER BY e.id
                """).param(request.materialRequestId()).query((row, index) -> new History(row.getString("action"), row.getString("actor_id"),
                row.getString("username"), row.getString("reason"), utc(row, "occurred_at"))).list();
        return new Detail(request, lines(request), history, issues(request.materialRequestId()), canCancel(request, actor));
    }

    private List<Issue> issues(String requestId) {
        var allocations = new HashMap<String, List<Allocation>>();
        var issuedRows = db.sql("""
                SELECT a.*, m.batch_id, m.location_id, m.quantity, m.balance_after, l.code, %s AS returned
                FROM warehouse_material_issue_allocation a JOIN warehouse_material_issue i ON i.id = a.issue_id
                JOIN warehouse_stock_movement m ON m.id = a.movement_id JOIN warehouse_location l ON l.id = m.location_id
                WHERE i.request_id = ? ORDER BY i.number, a.position
                """.formatted(RETURNED_FOR_ALLOCATION)).param(requestId).query((row, index) -> {
                    var issued = row.getBigDecimal("quantity").negate();
                    var returned = row.getBigDecimal("returned");
                    return Map.entry(row.getString("issue_id"), new Allocation(
                            row.getString("id"), row.getString("request_line_id"), row.getString("movement_id"), row.getString("batch_id"),
                            row.getString("location_id"), row.getString("code"), quantity(issued), quantity(returned),
                            quantity(issued.subtract(returned)), quantity(row.getBigDecimal("balance_after"))));
                }).list();
        for (var row : issuedRows) allocations.computeIfAbsent(row.getKey(), key -> new ArrayList<>()).add(row.getValue());
        var returns = returnsByIssue(requestId);
        var corrections = correctionsByIssue(requestId);
        return db.sql("""
                SELECT i.id, CONCAT('FL-', i.number) AS number, u.username, i.occurred_at
                FROM warehouse_material_issue i JOIN workshop_user u ON u.id = i.actor_id WHERE i.request_id = ? ORDER BY i.number
                """).param(requestId).query((row, index) -> {
                    String id = row.getString("id");
                    var correctionsForIssue = corrections.getOrDefault(id, List.of());
                    boolean reversed = correctionsForIssue.stream().anyMatch(correction -> correction.status() == CorrectionStatus.APPROVED);
                    var originalAllocations = allocations.getOrDefault(id, List.of());
                    var displayedAllocations = reversed ? originalAllocations.stream().map(Allocation::restoredByCorrection).toList()
                            : originalAllocations;
                    return new Issue(id, row.getString("number"), row.getString("username"), utc(row, "occurred_at"),
                            displayedAllocations, returns.getOrDefault(id, List.of()), correctionsForIssue, reversed);
                }).list();
    }

    private Map<String, List<IssueCorrection>> correctionsByIssue(String requestId) {
        var movements = new HashMap<String, List<CorrectionMovement>>();
        db.sql("""
                SELECT cm.correction_id, cm.allocation_id, a.movement_id AS original_movement_id, m.id AS movement_id,
                    m.batch_id, m.location_id, l.code, m.quantity, rl.specification->>'$.unit' AS unit
                FROM warehouse_issue_correction_movement cm JOIN warehouse_issue_correction c ON c.id = cm.correction_id
                JOIN warehouse_material_issue i ON i.id = c.issue_id
                JOIN warehouse_material_issue_allocation a ON a.id = cm.allocation_id
                JOIN warehouse_material_request_line rl ON rl.id = a.request_line_id
                JOIN warehouse_stock_movement m ON m.id = cm.movement_id JOIN warehouse_location l ON l.id = m.location_id
                WHERE i.request_id = ? ORDER BY a.position
                """).param(requestId).query((row, index) -> Map.entry(row.getString("correction_id"), new CorrectionMovement(
                row.getString("allocation_id"), row.getString("original_movement_id"), row.getString("movement_id"),
                row.getString("batch_id"), row.getString("location_id"), row.getString("code"), row.getString("unit"),
                quantity(row.getBigDecimal("quantity"))))).list().forEach(row ->
                movements.computeIfAbsent(row.getKey(), key -> new ArrayList<>()).add(row.getValue()));
        var result = new HashMap<String, List<IssueCorrection>>();
        db.sql("""
                SELECT c.*, requester.username AS requester_name, reviewer.username AS reviewer_name
                FROM warehouse_issue_correction c JOIN warehouse_material_issue i ON i.id = c.issue_id
                JOIN workshop_user requester ON requester.id = c.requested_by
                LEFT JOIN workshop_user reviewer ON reviewer.id = c.reviewed_by
                WHERE i.request_id = ? ORDER BY c.requested_at, c.id
                """).param(requestId).query((row, index) -> Map.entry(row.getString("issue_id"), new IssueCorrection(
                row.getString("id"), CorrectionStatus.valueOf(row.getString("status")), row.getString("reason"),
                row.getString("requested_by"), row.getString("requester_name"), utc(row, "requested_at"), row.getString("review_reason"),
                row.getString("reviewed_by"), row.getString("reviewer_name"), utc(row, "reviewed_at"),
                movements.getOrDefault(row.getString("id"), List.of())))).list().forEach(row ->
                result.computeIfAbsent(row.getKey(), key -> new ArrayList<>()).add(row.getValue()));
        return result;
    }

    private Map<String, List<MaterialReturn>> returnsByIssue(String requestId) {
        var linesByReturn = new HashMap<String, List<ReturnLine>>();
        var lines = db.sql("""
                SELECT rl.*, a.movement_id AS original_movement_id, m.batch_id, m.location_id, m.quantity, l.code,
                    request_line.specification->>'$.unit' AS unit
                FROM warehouse_material_return_line rl JOIN warehouse_material_return r ON r.id = rl.return_id
                JOIN warehouse_material_issue i ON i.id = r.issue_id
                JOIN warehouse_material_issue_allocation a ON a.id = rl.issue_allocation_id
                JOIN warehouse_material_request_line request_line ON request_line.id = a.request_line_id
                JOIN warehouse_stock_movement m ON m.id = rl.movement_id JOIN warehouse_location l ON l.id = m.location_id
                WHERE i.request_id = ? ORDER BY r.number, rl.position
                """).param(requestId).query((row, index) -> Map.entry(row.getString("return_id"), new ReturnLine(row.getString("id"),
                row.getString("issue_allocation_id"), row.getString("original_movement_id"), row.getString("movement_id"),
                row.getString("batch_id"), row.getString("location_id"), row.getString("code"), row.getString("unit"),
                quantity(row.getBigDecimal("quantity"))))).list();
        for (var line : lines) linesByReturn.computeIfAbsent(line.getKey(), key -> new ArrayList<>()).add(line.getValue());
        var returns = db.sql("""
                SELECT r.id, r.issue_id, CONCAT('TL-', r.number) AS number, r.reason, u.username, r.occurred_at
                FROM warehouse_material_return r JOIN warehouse_material_issue i ON i.id = r.issue_id
                JOIN workshop_user u ON u.id = r.actor_id WHERE i.request_id = ? ORDER BY r.number
                """).param(requestId).query((row, index) -> Map.entry(row.getString("issue_id"), new MaterialReturn(row.getString("id"),
                row.getString("number"), row.getString("username"), utc(row, "occurred_at"), row.getString("reason"),
                linesByReturn.getOrDefault(row.getString("id"), List.of())))).list();
        var byIssue = new HashMap<String, List<MaterialReturn>>();
        for (var item : returns) byIssue.computeIfAbsent(item.getKey(), key -> new ArrayList<>()).add(item.getValue());
        return byIssue;
    }

    private void appendEvent(String id, String action, String actor, String reason) {
        db.sql("""
                INSERT INTO warehouse_material_request_event(request_id, action, actor_id, reason, occurred_at)
                VALUES (?, ?, ?, ?, UTC_TIMESTAMP(6))
                """).params(id, action, actor, reason).update();
    }
}
