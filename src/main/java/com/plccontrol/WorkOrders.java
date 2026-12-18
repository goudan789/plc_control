package com.plccontrol;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.*;

@RestController
@RequestMapping("/api/v1")
class WorkOrders {
    private static final String UNASSIGNED = "UNASSIGNED";
    private static final String SOURCE = " FROM work_order w JOIN (" + Alerts.ALERT_ROWS + ") a ON a.id=w.alert_id";
    private static final String COLUMNS = """
            SELECT w.id,w.number,w.alert_id,w.status,w.assignee_id,w.version,w.created_at,w.updated_at,
                   a.host_id,a.alert_type,a.recovered_at
            """;
    private static final RowMapper<Summary> SUMMARY = (rs, row) -> new Summary(
            rs.getString("id"), String.format(Locale.ROOT, "WO-%06d", rs.getLong("number")),
            rs.getString("alert_id"), rs.getString("host_id"), rs.getString("alert_type"),
            rs.getString("status"), rs.getString("assignee_id"), rs.getLong("version"),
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
                   String status, String assigneeId, long version, Instant createdAt, Instant updatedAt,
                   Instant alertRecoveredAt) {}
    record Event(String action, String actorId, String actorName, Instant occurredAt, String fromStatus,
                 String toStatus, String detail) {}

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
        db.sql("SELECT id FROM host WHERE id=? FOR UPDATE").param(hostId).query(String.class).single();
        var existing = db.sql(COLUMNS + SOURCE + " WHERE w.alert_id=?").param(alert).query(SUMMARY).optional();
        if (existing.isPresent()) return ResponseEntity.ok(existing.get());

        String id = UUID.randomUUID().toString();
        var now = MonitorTime.utc(time.now());
        db.sql("INSERT INTO work_order(id,alert_id,status,version,created_at,updated_at) VALUES(?,?,?,1,?,?)")
                .params(id, alert, UNASSIGNED, now, now).update();
        try {
            db.sql("""
                    INSERT INTO work_order_event(work_order_id,action,actor_id,occurred_at,to_status,detail)
                    VALUES(?,'CREATED',?,?,?,?)
                    """).param(1, id).param(2, actor.userId()).param(3, now).param(4, UNASSIGNED)
                    .param(5, input == null ? null : input.note()).update();
        } catch (DataAccessException ex) {
            throw new ApiError(503, "TEMPORARILY_UNAVAILABLE", "工单暂未提交，请重试");
        }
        return ResponseEntity.status(201).body(order(id));
    }

    @GetMapping("/work-orders")
    @Transactional(readOnly = true)
    Map<String,Object> list(@RequestHeader(value = "Authorization", required = false) String header,
                            @RequestParam(required = false) String status,
                            @RequestParam(required = false) UUID assigneeId,
                            @RequestParam(required = false) UUID alertId,
                            @RequestParam(defaultValue = "1") int page,
                            @RequestParam(defaultValue = "20") int size) {
        access.role(header);
        if (page < 1) throw ApiError.field("page", "页码至少为 1");
        if (size < 1 || size > 100) throw ApiError.field("size", "每页数量应在 1 到 100 之间");
        if (status != null && !Set.of(UNASSIGNED, "IN_PROGRESS", "CLOSED").contains(status))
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
        access.role(header);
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
