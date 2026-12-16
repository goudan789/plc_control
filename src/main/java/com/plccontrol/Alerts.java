package com.plccontrol;

import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/alerts")
class Alerts {
    private static final String ALL_ALERTS = """
             FROM (SELECT id,host_id,host_id AS subject_id,alert_type,last_valid_at,detected_at,recovered_at,
                          recovery_session,first_at,second_at FROM host_alert
                   UNION ALL
                   SELECT a.id,c.host_id,c.id,a.alert_type,a.last_valid_at,a.detected_at,a.recovered_at,
                          a.recovery_session,a.first_at,a.second_at FROM collector_alert a JOIN collector c ON c.id=a.collector_id
             ) alerts
            """;
    private final JdbcClient db;
    private final Access access;

    Alerts(JdbcClient db, Access access) {
        this.db = db;
        this.access = access;
    }

    @GetMapping("/{alertId}")
    Map<String,Object> detail(@RequestHeader(value="Authorization",required=false) String header,
                              @PathVariable UUID alertId) {
        access.role(header);
        return db.sql("SELECT *" + ALL_ALERTS + " WHERE id=?").param(alertId.toString()).query(HostAlert.ROW)
                .optional().orElseThrow(() -> new ApiError(404,"NOT_FOUND","未找到告警")).details();
    }

    @GetMapping
    Map<String,Object> list(@RequestHeader(value="Authorization",required=false) String header,
                            @RequestParam(required=false) UUID hostId, @RequestParam(required=false) String type,
                            @RequestParam(required=false) String status, @RequestParam(required=false) Instant from,
                            @RequestParam(required=false) Instant to, @RequestParam(defaultValue="1") int page,
                            @RequestParam(defaultValue="20") int size) {
        access.role(header);
        if (page < 1) throw ApiError.field("page","页码至少为 1");
        if (size < 1 || size > 100) throw ApiError.field("size","每页数量应在 1 到 100 之间");
        if (type != null && !Set.of(HostAlert.TYPE,"COLLECTOR_HEARTBEAT_LOST","DATA_STALE").contains(type))
            throw ApiError.field("type","未知告警类型");
        if (status != null && !Set.of("ACTIVE","RECOVERED").contains(status)) throw ApiError.field("status","未知告警状态");
        if (from != null && to != null && !from.isBefore(to)) throw ApiError.field("to","结束时间须晚于开始时间");
        var where = new StringBuilder(ALL_ALERTS).append(" WHERE 1=1");
        var params = new HashMap<String,Object>();
        if (hostId != null) { where.append(" AND host_id=:host"); params.put("host",hostId.toString()); }
        if (type != null) { where.append(" AND alert_type=:type"); params.put("type",type); }
        if (status != null) where.append(status.equals("ACTIVE") ? " AND recovered_at IS NULL" : " AND recovered_at IS NOT NULL");
        if (from != null) { where.append(" AND detected_at>=:start"); params.put("start",MonitorTime.utc(from)); }
        if (to != null) { where.append(" AND detected_at<:end"); params.put("end",MonitorTime.utc(to)); }
        long total = db.sql("SELECT COUNT(*)" + where).params(params).query(Long.class).single();
        var items = db.sql("SELECT *" + where + " ORDER BY detected_at DESC,id DESC LIMIT :size OFFSET :offset")
                .params(params).param("size",size).param("offset",(page-1L)*size)
                .query(HostAlert.ROW).list().stream().map(HostAlert::details).toList();
        return Map.of("items",items,"total",total,"size",size,"page",page);
    }
}
