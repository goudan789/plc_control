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
import java.util.List;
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
    private final JdbcClient db;
    private final WarehouseLedger ledger;
    private final WarehouseRequestScope scope;

    enum Status { PENDING_ISSUE, CANCELLED }

    record Request(String materialRequestId, String number, String department, String purpose, String productionOrderNo,
                   Status status, long version, boolean hasIssued, String requestedBy, String requestedByName, String requestedAt) {}
    record Line(String requestLineId, String specificationId, MaterialSpecification specification, String requestedQuantity,
                String issuedQuantity, String returnedQuantity, String netIssuedQuantity, String pendingQuantity, String closedQuantity) {}
    record History(String action, String actorId, String actorName, String reason, String occurredAt) {}
    record Detail(Request request, List<Line> lines, List<History> history, List<Object> issues, boolean canCancel) {}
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

    private record Cancellation(long version, String requestId, String reason) {
        static Cancellation read(JsonNode body) {
            PlanDraft.requireObject(body, Set.of("version", "requestId", "reason"), "");
            return new Cancellation(PlanDraft.readVersion(body, true), PlanDraft.readId(body, "requestId", "", true).toString(),
                    PlanDraft.text(body, "reason", "", 500, true));
        }
    }

    WarehouseMaterialRequests(JdbcClient db, WarehouseLedger ledger, WarehouseRequestScope scope) {
        this.db = db;
        this.ledger = ledger;
        this.scope = scope;
    }

    @GetMapping("/departments")
    DepartmentOptions departments(@RequestAttribute(PRINCIPAL) Access.Principal principal) {
        return new DepartmentOptions(scope.departments(scope.department(principal)), maySubmit(principal));
    }

    @GetMapping
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Page<Request> list(@RequestAttribute(PRINCIPAL) Access.Principal principal,
                       @RequestParam(required = false) String department, @RequestParam(required = false) Status status,
                       @RequestParam(required = false) String keyword, @RequestParam(defaultValue = "1") int page,
                       @RequestParam(defaultValue = "20") int size) {
        validatePage(page, size);
        String ownDepartment = scope.department(principal);
        String filterDepartment = filterText("department", department, 120);
        if (ownDepartment != null && filterDepartment != null && !ownDepartment.equals(filterDepartment)) {
            throw new ApiError(403, "FORBIDDEN", "只能查询本人所属车间的领料单");
        }
        String effectiveDepartment = ownDepartment == null ? filterDepartment : ownDepartment;
        String search = filterText("keyword", keyword, 120);
        long total = listQuery("SELECT COUNT(*) " + FROM_REQUEST + FILTER, effectiveDepartment, status, search).query(Long.class).single();
        var items = paginate(listQuery(SELECT + FILTER + " ORDER BY r.requested_at DESC, r.id DESC", effectiveDepartment, status, search),
                page, size).query(this::mapRequest).list();
        return new Page<>(items, page, size, total);
    }

    @GetMapping("/{materialRequestId}")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Detail get(@RequestAttribute(PRINCIPAL) Access.Principal principal, @PathVariable UUID materialRequestId) {
        return detail(find(materialRequestId.toString(), scope.department(principal)), principal.userId());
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
        var input = Cancellation.read(body);
        String id = materialRequestId.toString();
        String actor = principal.userId();
        ledger.lock();
        String department = scope.department(principal);
        var current = find(id, department);
        if (!current.requestedBy().equals(actor)) throw new ApiError(403, "FORBIDDEN", "只有原申请人可以撤单");
        return ledger.replay(actor, "CANCEL_MATERIAL_REQUEST", id, input.requestId(), input, Detail.class).orElseGet(() -> {
            if (current.version() != input.version()) {
                throw new ApiError(409, "VERSION_CONFLICT", "领料单已更新，请刷新").with("version", current.version());
            }
            if (!canCancel(current, actor)) throw new ApiError(409, "REQUEST_NOT_CANCELLABLE", "只有尚未发料的待发单可以撤销");
            db.sql("UPDATE warehouse_material_request SET status = 'CANCELLED', version = version + 1 WHERE id = ?").param(id).update();
            appendEvent(id, "CANCELLED", actor, input.reason());
            return ledger.remember(actor, "CANCEL_MATERIAL_REQUEST", id, input.requestId(), input, detail(find(id, department), actor));
        });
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

    private Detail detail(Request request, String actor) {
        var lines = db.sql("SELECT * FROM warehouse_material_request_line WHERE request_id = ? ORDER BY position")
                .param(request.materialRequestId()).query((row, index) -> {
                    var requested = row.getBigDecimal("requested_quantity");
                    var issued = row.getBigDecimal("issued_quantity");
                    var returned = row.getBigDecimal("returned_quantity");
                    var closed = row.getBigDecimal("closed_quantity");
                    var pending = request.status() == Status.CANCELLED ? BigDecimal.ZERO : requested.subtract(issued).subtract(closed);
                    return new Line(row.getString("id"), row.getString("specification_id"), ledger.specification(row, "specification"),
                            quantity(requested), quantity(issued), quantity(returned), quantity(issued.subtract(returned)), quantity(pending), quantity(closed));
                }).list();
        var history = db.sql("""
                SELECT e.action, e.actor_id, u.username, e.reason, e.occurred_at
                FROM warehouse_material_request_event e JOIN workshop_user u ON u.id = e.actor_id
                WHERE e.request_id = ? ORDER BY e.id
                """).param(request.materialRequestId()).query((row, index) -> new History(row.getString("action"), row.getString("actor_id"),
                row.getString("username"), row.getString("reason"), utc(row, "occurred_at"))).list();
        return new Detail(request, lines, history, List.of(), canCancel(request, actor));
    }

    private void appendEvent(String id, String action, String actor, String reason) {
        db.sql("""
                INSERT INTO warehouse_material_request_event(request_id, action, actor_id, reason, occurred_at)
                VALUES (?, ?, ?, ?, UTC_TIMESTAMP(6))
                """).params(id, action, actor, reason).update();
    }
}
