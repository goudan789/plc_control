package com.plccontrol;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@RestController
@RequestMapping(PurchasePlans.API_PATH)
class PurchasePlans {
    static final String API_PATH = "/api/v1/purchase/plans";
    static final String REVIEW_PATH = "/{planId}/review";
    private static final String PLAN = "SELECT id AS plan_id, number, department, purpose, needed_on, status, version FROM purchase_plan ";
    private static final String FILTER = """
            WHERE (:keyword IS NULL OR LOCATE(:keyword, number) > 0 OR LOCATE(:keyword, purpose) > 0)
              AND (:status IS NULL OR status = :status)
              AND (:department IS NULL OR department = :department)
            """;
    private static final String SUBMISSIONS = """
            SELECT s.request_id, s.submitted_by, u.username AS submitted_by_name, s.submitted_at, s.requested_version, s.snapshot
            FROM purchase_plan_submission s LEFT JOIN workshop_user u ON u.id = s.submitted_by WHERE s.plan_id = :id
            """;
    private static final String REVIEWS = """
            SELECT r.submitted_version, r.request_id, r.reviewed_by, u.username AS reviewed_by_name, r.reviewed_at,
                   r.decision, r.reason
            FROM purchase_plan_review r LEFT JOIN workshop_user u ON u.id = r.reviewed_by WHERE r.plan_id = :id
            """;

    private final JdbcClient db;
    private final ObjectMapper json;
    private final ContractAllocations contractAllocations;

    PurchasePlans(JdbcClient db, ObjectMapper json, ContractAllocations contractAllocations) {
        this.db = db;
        this.json = json;
        this.contractAllocations = contractAllocations;
    }

    enum Status { DRAFT, PENDING_REVIEW, APPROVED, REJECTED }

    enum Decision {
        APPROVE(Status.APPROVED), REJECT(Status.REJECTED);

        private final Status result;

        Decision(Status result) {
            this.result = result;
        }
    }

    record Header(String planId, String number, String department, String purpose, LocalDate neededOn, Status status,
                  long version) {}
    record Line(String planLineId, String materialCode, String materialName, String unit, String quantity, String material,
                String grade, String widthMm, String thicknessMm, String widthToleranceMm, String thicknessToleranceMm) {}
    record Snapshot(Header plan, List<Line> lines) {}
    record Submission(String requestId, String submittedBy, String submittedByName, Instant submittedAt,
                      long requestedVersion, Snapshot snapshot) {}
    record Review(long submittedVersion, long resultVersion, String requestId, String reviewedBy, String reviewedByName,
                  Instant reviewedAt, Decision decision, String reason) {}
    record Detail(String planId, String number, String department, String purpose, LocalDate neededOn, Status status,
                  long version, List<Line> lines, List<Submission> submissions, List<Review> reviews,
                  Snapshot approvedSnapshot, List<ContractAllocations.Commitment> lineCommitments) {
        Detail(Snapshot data, List<Submission> submissions, List<Review> reviews,
               List<ContractAllocations.Commitment> lineCommitments) {
            this(data.plan().planId(), data.plan().number(), data.plan().department(), data.plan().purpose(),
                    data.plan().neededOn(), data.plan().status(), data.plan().version(), data.lines(), submissions, reviews,
                    data.plan().status() == Status.APPROVED ? submissions.get(submissions.size() - 1).snapshot() : null,
                    lineCommitments);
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
        return detail(snapshot(header), true);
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
        return new Detail(snapshot(header(id, false)), List.of(), List.of(), List.of());
    }

    @PutMapping("/{planId}")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Detail edit(@PathVariable UUID planId, @RequestAttribute(PurchaseAccess.ACTOR) String actor, @RequestBody JsonNode body) {
        var input = PlanDraft.read(body, true);
        String id = planId.toString();
        var current = header(id, true);
        requireEditable(current, input.version());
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
        return detail(snapshot(header(id, false)));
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
            return detail(saved.snapshot());
        }
        requireEditable(current, input.version());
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
        return detail(snapshot);
    }

    @PostMapping(REVIEW_PATH)
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Detail review(@PathVariable UUID planId, @RequestAttribute(PurchaseAccess.ACTOR) String actor, @RequestBody JsonNode body) {
        var input = PlanDraft.ReviewInput.read(body);
        String id = planId.toString();
        var current = header(id, true);
        String requestId = input.requestId().toString();
        var original = db.sql(REVIEWS + " AND r.reviewed_by = :actor AND r.request_id = :request")
                .param("id", id).param("actor", actor).param("request", requestId).query(this::mapReview).optional();
        if (original.isPresent()) {
            var saved = original.get();
            if (saved.submittedVersion() != input.version() || saved.decision() != input.decision()
                    || !Objects.equals(saved.reason(), input.reason())) {
                throw new ApiError(409, "IDEMPOTENCY_KEY_REUSED", "此请求号已用于另一项审核操作");
            }
            var data = submittedVersion(id, saved.submittedVersion()).snapshot();
            var plan = data.plan();
            var outcome = new Header(plan.planId(), plan.number(), plan.department(), plan.purpose(), plan.neededOn(),
                    saved.decision().result, saved.resultVersion());
            return detail(new Snapshot(outcome, data.lines()));
        }
        if (current.status() != Status.PENDING_REVIEW || current.version() != input.version()) throw conflict(current);
        var submission = submittedVersion(id, current.version());
        if (actor.equals(submission.submittedBy())) {
            throw new ApiError(403, "PURCHASE_PLAN_SELF_REVIEW", "本轮提交人不能审核自己的采购计划");
        }
        db.sql("""
                UPDATE purchase_plan SET status = ?, version = version + 1, updated_by = ?, updated_at = UTC_TIMESTAMP(6)
                WHERE id = ?
                """).params(input.decision().result.name(), actor, id).update();
        db.sql("""
                INSERT INTO purchase_plan_review(plan_id, submitted_version, reviewed_by, request_id, decision, reason, reviewed_at)
                VALUES (?, ?, ?, ?, ?, ?, UTC_TIMESTAMP(6))
                """).params(id, current.version(), actor, requestId, input.decision().name(), input.reason()).update();
        return detail(snapshot(header(id, false)));
    }

    private Detail detail(Snapshot data) {
        return detail(data, false);
    }

    private Detail detail(Snapshot data, boolean current) {
        String id = data.plan().planId();
        long version = data.plan().version();
        var submitted = db.sql(SUBMISSIONS + " AND s.submitted_version <= :version ORDER BY s.submitted_version")
                .param("id", id).param("version", version).query(this::mapSubmission).list();
        var reviewed = db.sql(REVIEWS + " AND r.submitted_version < :version ORDER BY r.submitted_version")
                .param("id", id).param("version", version).query(this::mapReview).list();
        // Approval replay describes the original decision. Later contracts belong to the current detail only.
        var commitments = data.plan().status() == Status.APPROVED ? contractAllocations.commitments(data.lines(), current) : List.<ContractAllocations.Commitment>of();
        return new Detail(data, submitted, reviewed, commitments);
    }

    private Optional<Submission> submission(String id, String actor, String requestId) {
        return db.sql(SUBMISSIONS + " AND s.submitted_by = :actor AND s.request_id = :request")
                .param("id", id).param("actor", actor).param("request", requestId).query(this::mapSubmission).optional();
    }

    private Submission submittedVersion(String id, long version) {
        return db.sql(SUBMISSIONS + " AND s.submitted_version = :version").param("id", id).param("version", version)
                .query(this::mapSubmission).single();
    }

    private Submission mapSubmission(ResultSet row, int index) throws SQLException {
        try {
            return new Submission(row.getString("request_id"), row.getString("submitted_by"), row.getString("submitted_by_name"),
                    row.getObject("submitted_at", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                    row.getLong("requested_version"), json.readValue(row.getString("snapshot"), Snapshot.class));
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Invalid stored purchase plan snapshot", error);
        }
    }

    private Review mapReview(ResultSet row, int index) throws SQLException {
        long submittedVersion = row.getLong("submitted_version");
        return new Review(submittedVersion, submittedVersion + 1, row.getString("request_id"), row.getString("reviewed_by"),
                row.getString("reviewed_by_name"), row.getObject("reviewed_at", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                Decision.valueOf(row.getString("decision")), row.getString("reason"));
    }

    private String encode(Snapshot snapshot) {
        try {
            return json.writeValueAsString(snapshot);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Could not save purchase plan snapshot", error);
        }
    }

    private static void requireEditable(Header header, long version) {
        if ((header.status() != Status.DRAFT && header.status() != Status.REJECTED) || header.version() != version) {
            throw conflict(header);
        }
    }

    private static ApiError conflict(Header header) {
        return new ApiError(409, "PURCHASE_PLAN_STATE_CONFLICT", "计划状态或版本已变化，请刷新后核对")
                .with("currentVersion", header.version()).with("currentStatus", header.status());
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
