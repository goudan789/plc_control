package com.plccontrol;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;

@RestController
@RequestMapping("/api/v1")
class WorkOrders {
    private static final String UNASSIGNED = "UNASSIGNED";
    private static final String IN_PROGRESS = "IN_PROGRESS";
    private static final String CLOSED = "CLOSED";
    private static final String SOURCE = " FROM work_order w JOIN (" + Alerts.ALERT_ROWS + ") a ON a.id=w.alert_id"
            + " LEFT JOIN workshop_user assignee ON assignee.id=w.assignee_id";
    private static final String COLUMNS = """
            SELECT w.id,w.number,w.alert_id,w.status,w.assignee_id,w.version,w.created_at,w.updated_at,
                   a.host_id,a.alert_type,a.recovered_at,assignee.username AS assignee_name
            """;
    private static final RowMapper<Summary> SUMMARY = (rs, row) -> new Summary(
            rs.getString("id"), String.format(Locale.ROOT, "WO-%06d", rs.getLong("number")),
            rs.getString("alert_id"), rs.getString("host_id"), rs.getString("alert_type"),
            rs.getString("status"), rs.getString("assignee_id"), rs.getString("assignee_name"), rs.getLong("version"),
            HostAlert.timestamp(rs, "created_at"), HostAlert.timestamp(rs, "updated_at"),
            HostAlert.timestamp(rs, "recovered_at"));

    private final JdbcClient db;
    private final Access access;
    private final MonitorTime time;
    private final Alerts alerts;

    WorkOrders(JdbcClient db, Access access, MonitorTime time, Alerts alerts) {
        this.db = db;
        this.access = access;
        this.time = time;
        this.alerts = alerts;
    }

    record Create(@Size(max = 200) String note) {
        Create {
            if (note != null) {
                note = note.strip();
                if (note.isEmpty()) note = null;
            }
        }
    }

    record Summary(String workOrderId, String workOrderNumber, String alertId, String hostId, String alertType,
                   String status, String assigneeId, String assigneeName, long version, Instant createdAt, Instant updatedAt,
                   Instant alertRecoveredAt) {}
    record Event(String action, String actorId, String actorName, Instant occurredAt, String fromStatus,
                 String toStatus, String detail) {}

    record Claim(@Positive long version) {}
    record Close(@Positive long version, JsonNode resolution) {}
    record Release(@Positive long version, JsonNode reason) {}

    @PostMapping("/alerts/{alertId}/work-order")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    ResponseEntity<Summary> create(@RequestHeader(value = "Authorization", required = false) String header,
                                  @PathVariable UUID alertId, @Valid @RequestBody(required = false) Create input) {
        var actor = access.principal(header);
        if (!"DUTY".equals(actor.userRole())) throw new ApiError(403, "FORBIDDEN", "仅值班员可从告警建单");
        String alert = alertId.toString();
        String hostId = db.sql("SELECT host_id FROM (" + Alerts.ALERT_ROWS + ") a WHERE id=?")
                .param(alert).query(String.class).optional()
                .orElseThrow(() -> new ApiError(404, "NOT_FOUND", "未找到告警"));
        // Same owning-host lock as alert evaluation and later work-order actions.
        lockHost(hostId);
        var existing = db.sql(COLUMNS + SOURCE + " WHERE w.alert_id=?").param(alert).query(SUMMARY).optional();
        if (existing.isPresent()) return ResponseEntity.ok(existing.get());

        String id = UUID.randomUUID().toString();
        var now = MonitorTime.utc(time.now());
        db.sql("INSERT INTO work_order(id,alert_id,status,version,created_at,updated_at) VALUES(?,?,?,1,?,?)")
                .params(id, alert, UNASSIGNED, now, now).update();
        appendEvent(id, "CREATED", actor.userId(), now, null, UNASSIGNED, input == null ? null : input.note());
        return ResponseEntity.status(201).body(order(id));
    }

    @PostMapping("/work-orders/{workOrderId}/claim")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Summary claim(@RequestHeader(value = "Authorization", required = false) String header,
                  @PathVariable UUID workOrderId, @Valid @RequestBody Claim input) {
        String actor = repairer(header);
        String id = workOrderId.toString();
        var current = lockForAction(id);
        requireVersionAndState(current, input.version(), UNASSIGNED);
        var now = MonitorTime.utc(time.now());
        int changed = db.sql("""
                UPDATE work_order SET status=?,assignee_id=?,version=version+1,updated_at=?
                WHERE id=? AND status=? AND version=? AND assignee_id IS NULL
                """).params(IN_PROGRESS, actor, now, id, UNASSIGNED, input.version()).update();
        if (changed != 1) throw conflict(order(id));
        appendEvent(id, "CLAIMED", actor, now, UNASSIGNED, IN_PROGRESS, null);
        return order(id);
    }

    @PostMapping("/work-orders/{workOrderId}/release")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Summary release(@RequestHeader(value = "Authorization", required = false) String header,
                    @PathVariable UUID workOrderId, @Valid @RequestBody Release input) {
        var actor = access.principal(header);
        if (!"DUTY".equals(actor.userRole())) throw new ApiError(403, "FORBIDDEN", "仅值班员可退回工单");
        String reason = requiredText(input.reason(), "reason", "退回原因", 200);
        String id = workOrderId.toString();
        var current = lockForAction(id);
        requireVersionAndState(current, input.version(), IN_PROGRESS);
        var now = MonitorTime.utc(time.now());
        int changed = db.sql("""
                UPDATE work_order SET status=?,assignee_id=NULL,version=version+1,updated_at=?
                WHERE id=? AND status=? AND version=?
                """).params(UNASSIGNED, now, id, IN_PROGRESS, input.version()).update();
        if (changed != 1) throw conflict(order(id));
        appendEvent(id, "RELEASED", actor.userId(), now, IN_PROGRESS, UNASSIGNED, reason);
        return order(id);
    }

    @PostMapping("/work-orders/{workOrderId}/close")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Summary close(@RequestHeader(value = "Authorization", required = false) String header,
                  @PathVariable UUID workOrderId, @Valid @RequestBody Close input) {
        String actor = repairer(header);
        String id = workOrderId.toString();
        var current = lockForAction(id);
        if (!actor.equals(current.assigneeId())) {
            if (input.version() < current.version() && claimedAtVersion(id, actor, input.version())) {
                throw conflict(current);
            }
            throw new ApiError(403, "FORBIDDEN", "仅当前认领人可结单");
        }
        String resolution = requiredText(input.resolution(), "resolution", "处理结果", 1000);
        requireVersionAndState(current, input.version(), IN_PROGRESS);
        if (current.alertRecoveredAt() == null) {
            throw orderError(current, "ALERT_NOT_RECOVERED", "关联告警尚未恢复");
        }
        var now = MonitorTime.utc(time.now());
        int changed = db.sql("""
                UPDATE work_order SET status=?,version=version+1,updated_at=?
                WHERE id=? AND status=? AND version=? AND assignee_id=?
                """).params(CLOSED, now, id, IN_PROGRESS, input.version(), actor).update();
        if (changed != 1) throw conflict(order(id));
        appendEvent(id, "CLOSED", actor, now, IN_PROGRESS, CLOSED, resolution);
        return order(id);
    }

    private static String requiredText(JsonNode value, String field, String label, int max) {
        if (value == null || !value.isTextual()) throw ApiError.field(field, label + "须为文本");
        String raw = value.asText();
        int start = 0;
        int end = raw.length();
        while (start < end && isSpace(raw.charAt(start))) start++;
        while (end > start && isSpace(raw.charAt(end - 1))) end--;
        String text = raw.substring(start, end);
        if (text.isEmpty() || text.codePointCount(0, text.length()) > max) {
            throw ApiError.field(field, label + "须为 1 到 " + max + " 个字符");
        }
        return text;
    }

    private static boolean isSpace(char character) {
        return Character.isWhitespace(character) || Character.isSpaceChar(character) || character == '\uFEFF';
    }

    private boolean claimedAtVersion(String id, String actor, long version) {
        // Creation starts at version 1. Every subsequent version appends exactly one event under the work-order lock.
        return db.sql("""
                SELECT action='CLAIMED' AND actor_id=? FROM work_order_event
                WHERE work_order_id=? ORDER BY id LIMIT 1 OFFSET ?
                """).params(actor, id, version - 1).query(Boolean.class).optional().orElse(false);
    }

    private String repairer(String header) {
        var actor = access.principal(header);
        if (!"REPAIR".equals(actor.userRole())) throw new ApiError(403, "FORBIDDEN", "仅维修员可处理工单");
        return actor.userId();
    }

    private void lockHost(String hostId) {
        db.sql("SELECT id FROM host WHERE id=? FOR UPDATE").param(hostId).query(String.class).single();
    }

    private Summary lockForAction(String id) {
        lockHost(order(id).hostId());
        db.sql("SELECT id FROM work_order WHERE id=? FOR UPDATE").param(id).query(String.class).single();
        return order(id);
    }

    private void requireVersionAndState(Summary current, long version, String state) {
        if (current.version() != version || !state.equals(current.status())) throw conflict(current);
    }

    private ApiError conflict(Summary current) {
        return orderError(current, "WORK_ORDER_STATE_CONFLICT", "工单状态已变化，请查看当前工单后再操作");
    }

    private ApiError orderError(Summary current, String code, String message) {
        return new ApiError(409, code, message)
                .with("status", current.status()).with("version", current.version())
                .with("assigneeId", current.assigneeId()).with("assigneeName", current.assigneeName());
    }

    private void appendEvent(String id, String action, String actor, LocalDateTime now,
                             String from, String to, String detail) {
        try {
            db.sql("""
                    INSERT INTO work_order_event(work_order_id,action,actor_id,occurred_at,from_status,to_status,detail)
                    VALUES(?,?,?,?,?,?,?)
                    """).param(1, id).param(2, action).param(3, actor).param(4, now)
                    .param(5, from).param(6, to).param(7, detail).update();
        } catch (DataAccessException ex) {
            throw new ApiError(503, "TEMPORARILY_UNAVAILABLE", "工单记录暂不可提交，请查看详情后重试");
        }
    }

    @GetMapping("/work-orders")
    @Transactional(readOnly = true)
    Map<String,Object> list(@RequestHeader(value = "Authorization", required = false) String header,
                            @RequestParam(required = false) String status,
                            @RequestParam(required = false) UUID assigneeId,
                            @RequestParam(required = false) UUID alertId,
                            @RequestParam(defaultValue = "1") int page,
                            @RequestParam(defaultValue = "20") int size) {
        access.requireWorkshopViewer(header);
        if (page < 1) throw ApiError.field("page", "页码至少为 1");
        if (size < 1 || size > 100) throw ApiError.field("size", "每页数量应在 1 到 100 之间");
        if (status != null && !Set.of(UNASSIGNED, IN_PROGRESS, CLOSED).contains(status))
            throw ApiError.field("status", "未知工单状态");

        StringBuilder where = new StringBuilder(" WHERE 1=1");
        var params = new HashMap<String,Object>();
        if (status != null) {
            where.append(" AND w.status=:status");
            params.put("status", status);
        }
        if (assigneeId != null) {
            where.append(" AND w.assignee_id=:assignee");
            params.put("assignee", assigneeId.toString());
        }
        if (alertId != null) {
            where.append(" AND w.alert_id=:alert");
            params.put("alert", alertId.toString());
        }
        long total = db.sql("SELECT COUNT(*) FROM work_order w" + where).params(params).query(Long.class).single();
        var items = db.sql(COLUMNS + SOURCE + where + " ORDER BY w.created_at DESC,w.id DESC LIMIT :size OFFSET :offset")
                .params(params).param("size", size).param("offset", (page - 1L) * size).query(SUMMARY).list();
        return Map.of("items", items, "page", page, "size", size, "total", total);
    }

    @GetMapping("/work-orders/{workOrderId}")
    @Transactional(readOnly = true)
    Detail detail(@RequestHeader(value = "Authorization", required = false) String header,
                  @PathVariable UUID workOrderId) {
        access.requireWorkshopViewer(header);
        String id = workOrderId.toString();
        var order = order(id);
        var events = db.sql("""
                SELECT e.*,u.username FROM work_order_event e JOIN workshop_user u ON u.id=e.actor_id
                WHERE e.work_order_id=? ORDER BY e.id
                """).param(id).query((rs, row) -> new Event(rs.getString("action"), rs.getString("actor_id"),
                rs.getString("username"), HostAlert.timestamp(rs, "occurred_at"), rs.getString("from_status"),
                rs.getString("to_status"), rs.getString("detail"))).list();
        return new Detail(order, alerts.find(order.alertId()), events);
    }

    record Detail(@com.fasterxml.jackson.annotation.JsonUnwrapped Summary order,
                  Map<String,Object> alert, List<Event> events) {}

    private Summary order(String id) {
        return db.sql(COLUMNS + SOURCE + " WHERE w.id=?").param(id).query(SUMMARY).optional()
                .orElseThrow(() -> new ApiError(404, "NOT_FOUND", "未找到工单"));
    }
}
