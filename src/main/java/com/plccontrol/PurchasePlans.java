package com.plccontrol;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/purchase/plans")
class PurchasePlans {
    private static final String PLAN = "SELECT id AS plan_id, number, department, purpose, needed_on, status, version FROM purchase_plan ";
    private static final String FILTER = """
            WHERE (:keyword IS NULL OR LOCATE(:keyword, number) > 0 OR LOCATE(:keyword, purpose) > 0)
              AND (:status IS NULL OR status = :status)
              AND (:department IS NULL OR department = :department)
            """;
    private static final String SUBMISSIONS = """
            SELECT request_id, submitted_by, submitted_at, requested_version, snapshot
            FROM purchase_plan_submission WHERE plan_id = :id
            """;

    private final JdbcClient db;
    private final ObjectMapper json;

    PurchasePlans(JdbcClient db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    enum Status { DRAFT, PENDING_REVIEW }

    record Header(String planId, String number, String department, String purpose, LocalDate neededOn, Status status,
                  long version) {}
    record Line(String planLineId, String materialCode, String materialName, String unit, String quantity, String material,
                String grade, String widthMm, String thicknessMm, String widthToleranceMm, String thicknessToleranceMm) {}
    record Snapshot(Header plan, List<Line> lines) {}
    record Submission(String requestId, String submittedBy, Instant submittedAt, long requestedVersion, Snapshot snapshot) {}
    record Detail(String planId, String number, String department, String purpose, LocalDate neededOn, Status status,
                  long version, List<Line> lines, List<Submission> submissions) {
        Detail(Snapshot data, List<Submission> submissions) {
            this(data.plan().planId(), data.plan().number(), data.plan().department(), data.plan().purpose(),
                    data.plan().neededOn(), data.plan().status(), data.plan().version(), data.lines(), submissions);
        }
    }
    record Page(List<Header> items, int page, int size, long total) {}

    @GetMapping
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Page list(@RequestParam(required = false) String keyword, @RequestParam(required = false) Status status,
              @RequestParam(required = false) String department, @RequestParam(defaultValue = "1") int page,
              @RequestParam(defaultValue = "20") int size) {
        keyword = Suppliers.clean(keyword);
        department = Suppliers.clean(department);
        if (keyword != null && keyword.length() > 120) throw ApiError.field("keyword", "关键字最多 120 字符");
        if (department != null && department.length() > 120) throw ApiError.field("department", "车间最多 120 字符");
        if (page < 1) throw ApiError.field("page", "页码必须大于零");
        if (size < 1 || size > 100) throw ApiError.field("size", "每页条数须为 1 到 100");
        String statusValue = status == null ? null : status.name();
        var items = filter(PLAN + FILTER + " ORDER BY created_at DESC, id DESC LIMIT :size OFFSET :offset",
                keyword, statusValue, department).param("size", size).param("offset", (long) (page - 1) * size)
                .query(Header.class).list();
        long total = filter("SELECT COUNT(*) FROM purchase_plan " + FILTER, keyword, statusValue, department)
                .query(Long.class).single();
        return new Page(items, page, size, total);
    }

    @GetMapping("/{planId}")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Detail get(@PathVariable UUID planId) {
        var header = header(planId.toString(), false);
        return new Detail(snapshot(header), submissions(header.planId()));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    Detail create(@RequestAttribute(PurchaseAccess.ACTOR) String actor, @RequestBody JsonNode body) {
        var input = PlanDraft.read(body, false);
        String id = UUID.randomUUID().toString();
        String number = "CG-" + id.replace("-", "").substring(0, 20).toUpperCase(Locale.ROOT);
        db.sql("""
                INSERT INTO purchase_plan(id, number, department, purpose, needed_on, status, version, created_by,
                                          created_at, updated_by, updated_at)
                VALUES (?, ?, ?, ?, ?, 'DRAFT', 1, ?, UTC_TIMESTAMP(6), ?, UTC_TIMESTAMP(6))
                """).params(id, number, input.department(), input.purpose(), input.neededOn(), actor, actor).update();
        saveLines(id, input.lines());
        return new Detail(snapshot(header(id, false)), List.of());
    }

    @PutMapping("/{planId}")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Detail edit(@PathVariable UUID planId, @RequestAttribute(PurchaseAccess.ACTOR) String actor, @RequestBody JsonNode body) {
        var input = PlanDraft.read(body, true);
        String id = planId.toString();
        var current = header(id, true);
        requireDraft(current, input.version());
        var oldIds = new HashSet<>(lines(id).stream().map(Line::planLineId).toList());
        for (int i = 0; i < input.lines().size(); i++) {
            var lineId = input.lines().get(i).planLineId();
            if (lineId != null && !oldIds.remove(lineId.toString())) {
                throw ApiError.field("lines[" + i + "].planLineId", "明细不属于这张计划或已重复填写");
            }
        }
        db.sql("""
                UPDATE purchase_plan SET department = ?, purpose = ?, needed_on = ?, version = version + 1,
                    updated_by = ?, updated_at = UTC_TIMESTAMP(6) WHERE id = ?
                """).params(input.department(), input.purpose(), input.neededOn(), actor, id).update();
        db.sql("DELETE FROM purchase_plan_line WHERE plan_id = ?").param(id).update();
        saveLines(id, input.lines());
        return new Detail(snapshot(header(id, false)), submissions(id));
    }

    @PostMapping("/{planId}/submit")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Detail submit(@PathVariable UUID planId, @RequestAttribute(PurchaseAccess.ACTOR) String actor, @RequestBody JsonNode body) {
        var input = PlanDraft.Submit.read(body);
        String id = planId.toString();
        var current = header(id, true);
        String requestId = input.requestId().toString();
        var original = submission(id, actor, requestId);
        if (original.isPresent()) {
            var saved = original.get();
            if (saved.requestedVersion() != input.version()) {
                throw new ApiError(409, "IDEMPOTENCY_KEY_REUSED", "此请求号已用于另一个计划版本");
            }
            return submittedDetail(saved);
        }
        requireDraft(current, input.version());
        db.sql("""
                UPDATE purchase_plan SET status = 'PENDING_REVIEW', version = version + 1,
                    updated_by = ?, updated_at = UTC_TIMESTAMP(6) WHERE id = ?
                """).params(actor, id).update();
        var snapshot = snapshot(header(id, false));
        db.sql("""
                INSERT INTO purchase_plan_submission(plan_id, submitted_by, request_id, requested_version,
                                                     submitted_version, submitted_at, snapshot)
                VALUES (?, ?, ?, ?, ?, UTC_TIMESTAMP(6), ?)
                """).params(id, actor, requestId, input.version(), snapshot.plan().version(), encode(snapshot)).update();
        return submittedDetail(submission(id, actor, requestId).orElseThrow());
    }

    private Detail submittedDetail(Submission submitted) {
        var data = submitted.snapshot();
        var history = submissions(data.plan().planId()).stream()
                .filter(entry -> entry.snapshot().plan().version() <= data.plan().version()).toList();
        return new Detail(data, history);
    }

    private Optional<Submission> submission(String id, String actor, String requestId) {
        return db.sql(SUBMISSIONS + " AND submitted_by = :actor AND request_id = :request")
                .param("id", id).param("actor", actor).param("request", requestId).query(this::mapSubmission).optional();
    }

    private List<Submission> submissions(String id) {
        return db.sql(SUBMISSIONS + " ORDER BY submitted_version").param("id", id).query(this::mapSubmission).list();
    }

    private Submission mapSubmission(java.sql.ResultSet row, int index) throws java.sql.SQLException {
        try {
            return new Submission(row.getString("request_id"), row.getString("submitted_by"),
                    row.getObject("submitted_at", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                    row.getLong("requested_version"), json.readValue(row.getString("snapshot"), Snapshot.class));
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Invalid stored purchase plan snapshot", error);
        }
    }

    private String encode(Snapshot snapshot) {
        try {
            return json.writeValueAsString(snapshot);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Could not save purchase plan snapshot", error);
        }
    }

    private static void requireDraft(Header header, long version) {
        if (header.status() != Status.DRAFT || header.version() != version) {
            throw new ApiError(409, "PURCHASE_PLAN_STATE_CONFLICT", "计划状态或版本已变化，请刷新后核对")
                    .with("currentVersion", header.version()).with("currentStatus", header.status());
        }
    }

    private JdbcClient.StatementSpec filter(String sql, String keyword, String status, String department) {
        return db.sql(sql).param("keyword", keyword).param("status", status).param("department", department);
    }

    private Header header(String id, boolean lock) {
        return db.sql(PLAN + " WHERE id = ?" + (lock ? " FOR UPDATE" : "")).param(id).query(Header.class).optional()
                .orElseThrow(() -> new ApiError(404, "NOT_FOUND", "未找到采购计划"));
    }

    private Snapshot snapshot(Header header) {
        return new Snapshot(header, lines(header.planId()));
    }

    private List<Line> lines(String id) {
        return db.sql("""
                SELECT id AS plan_line_id, material_code, material_name, unit, quantity, material, grade,
                    width_mm, thickness_mm, width_tolerance_mm, thickness_tolerance_mm
                FROM purchase_plan_line WHERE plan_id = ? ORDER BY position
                """).param(id).query(Line.class).list();
    }

    private void saveLines(String id, List<PlanDraft.Line> lines) {
        for (int index = 0; index < lines.size(); index++) {
            var line = lines.get(index);
            UUID lineId = line.planLineId() == null ? UUID.randomUUID() : line.planLineId();
            db.sql("""
                    INSERT INTO purchase_plan_line(id, plan_id, position, material_code, material_name, unit, quantity,
                        material, grade, width_mm, thickness_mm, width_tolerance_mm, thickness_tolerance_mm)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """).params(lineId.toString(), id, index, line.materialCode(), line.materialName(), line.unit(), line.quantity(),
                    line.material(), line.grade(), line.widthMm(), line.thicknessMm(), line.widthToleranceMm(),
                    line.thicknessToleranceMm()).update();
        }
    }
}
