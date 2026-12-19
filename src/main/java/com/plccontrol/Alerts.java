package com.plccontrol;

import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/alerts")
class Alerts {
    static final String ALERT_ROWS = """
                   SELECT id,host_id,host_id AS subject_id,alert_type,last_valid_at,detected_at,recovered_at,
                          recovery_session,first_at,second_at,NULL AS sample_baseline,
                          NULL AS last_sampled_at,NULL AS last_received_at,NULL AS recovery_sample_seq,
                          NULL AS recovery_sampled_at,NULL AS recovery_received_at FROM host_alert
                   UNION ALL
                   SELECT a.id,c.host_id,c.id,a.alert_type,a.last_valid_at,a.detected_at,a.recovered_at,
                          a.recovery_session,a.first_at,a.second_at,NULL,NULL,NULL,NULL,NULL,NULL
                          FROM collector_alert a JOIN collector c ON c.id=a.collector_id
                   UNION ALL
                   SELECT a.id,c.host_id,c.id,'DATA_STALE',NULL,a.detected_at,a.recovered_at,
                          a.recovery_session,NULL,NULL,a.baseline_at,a.last_sampled_at,a.last_received_at,
                          a.recovery_sample_seq,a.recovery_sampled_at,a.recovery_received_at
                          FROM data_stale_alert a JOIN collector c ON c.id=a.collector_id
            """;
    private static final String ALL_ALERTS = " FROM (" + ALERT_ROWS + ") alerts";
    private static final String WITH_WORK_ORDER = " LEFT JOIN work_order w ON w.alert_id=alerts.id";
    private static final String COLUMNS = "SELECT alerts.*,w.id AS work_order_id";
    private static final org.springframework.jdbc.core.RowMapper<Map<String,Object>> ALERT_DETAILS = (rs, row) -> {
        var details = HostAlert.ROW.mapRow(rs, row).details();
        details.put("workOrderId", rs.getString("work_order_id"));
        if (Sampling.ALERT_TYPE.equals(rs.getString("alert_type"))) {
            var trigger = new LinkedHashMap<String,Object>();
            trigger.put("baselineAt", HostAlert.timestamp(rs, "sample_baseline"));
            trigger.put("lastLiveSampledAt", HostAlert.timestamp(rs, "last_sampled_at"));
            trigger.put("lastLiveReceivedAt", HostAlert.timestamp(rs, "last_received_at"));
            details.put("triggerEvidence", trigger);
            Instant sampledAt = HostAlert.timestamp(rs, "recovery_sampled_at");
            details.put("recoveryEvidence", sampledAt == null ? Map.of() : Map.of(
                    "sampleSeq", rs.getLong("recovery_sample_seq"), "sampledAt", sampledAt,
                    "receivedAt", HostAlert.timestamp(rs, "recovery_received_at"),
                    "sessionId", rs.getString("recovery_session")));
        }
        return details;
    };

    private final JdbcClient db;
    private final Access access;
    private final Pauses pauses;

    Alerts(JdbcClient db, Access access, Pauses pauses) {
        this.db = db;
        this.access = access;
        this.pauses = pauses;
    }

    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    @GetMapping("/{alertId}")
    Map<String,Object> detail(@RequestHeader(value="Authorization",required=false) String header,
                              @PathVariable UUID alertId) {
        access.requireWorkshopViewer(header);
        return find(alertId.toString());
    }

    Map<String,Object> find(String alertId) {
        var detail = db.sql(COLUMNS + ALL_ALERTS + WITH_WORK_ORDER + " WHERE alerts.id=?").param(alertId)
                .query((rs, row) -> new AlertWithHost(rs.getString("host_id"), ALERT_DETAILS.mapRow(rs, row)))
                .optional().orElseThrow(() -> new ApiError(404,"NOT_FOUND","未找到告警"));
        var values = detail.details();
        var history = pauses.duringAlert(detail.hostId(), (String) values.get("subjectId"),
                (Instant) values.get("detectedAt"), (Instant) values.get("recoveredAt"));
        values.put("pauseIds", history.stream().map(Pauses.Pause::pauseId).toList());
        values.put("pauses", history);
        return values;
    }

    private record AlertWithHost(String hostId, Map<String,Object> details) {}

    @GetMapping
    Map<String,Object> list(@RequestHeader(value="Authorization",required=false) String header,
                            @RequestParam(required=false) UUID hostId, @RequestParam(required=false) String type,
                            @RequestParam(required=false) String status, @RequestParam(required=false) Instant from,
                            @RequestParam(required=false) Instant to, @RequestParam(defaultValue="1") int page,
                            @RequestParam(defaultValue="20") int size) {
        access.requireWorkshopViewer(header);
        if (page < 1) throw ApiError.field("page","页码至少为 1");
        if (size < 1 || size > 100) throw ApiError.field("size","每页数量应在 1 到 100 之间");
        if (type != null && !Set.of(HostAlert.TYPE,"COLLECTOR_HEARTBEAT_LOST","DATA_STALE").contains(type))
            throw ApiError.field("type","未知告警类型");
        if (status != null && !Set.of("ACTIVE","RECOVERED").contains(status)) throw ApiError.field("status","未知告警状态");
        if (from != null && to != null && !from.isBefore(to)) throw ApiError.field("to","结束时间须晚于开始时间");
        var where = new StringBuilder(" WHERE 1=1");
        var params = new HashMap<String,Object>();
        if (hostId != null) { where.append(" AND host_id=:host"); params.put("host",hostId.toString()); }
        if (type != null) { where.append(" AND alert_type=:type"); params.put("type",type); }
        if (status != null) where.append(status.equals("ACTIVE") ? " AND recovered_at IS NULL" : " AND recovered_at IS NOT NULL");
        if (from != null) { where.append(" AND detected_at>=:start"); params.put("start",MonitorTime.utc(from)); }
        if (to != null) { where.append(" AND detected_at<:end"); params.put("end",MonitorTime.utc(to)); }
        long total = db.sql("SELECT COUNT(*)" + ALL_ALERTS + where).params(params).query(Long.class).single();
        var items = db.sql(COLUMNS + ALL_ALERTS + WITH_WORK_ORDER + where + " ORDER BY detected_at DESC,alerts.id DESC LIMIT :size OFFSET :offset")
                .params(params).param("size",size).param("offset",(page-1L)*size)
                .query(ALERT_DETAILS).list();
        return Map.of("items",items,"total",total,"size",size,"page",page);
    }
}
