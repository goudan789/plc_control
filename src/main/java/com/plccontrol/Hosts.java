package com.plccontrol;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.*;

import java.time.*;
import java.util.*;

@RestController
@RequestMapping("/api/v1/hosts")
class Hosts {
    private final JdbcClient db;
    private final Access access;
    private final Pauses pauses;

    Hosts(JdbcClient db, Access access, Pauses pauses) {
        this.db = db;
        this.access = access;
        this.pauses = pauses;
    }

    record Registration(@NotNull @Pattern(regexp = "[A-Za-z0-9_-]{1,32}") String code,
                        @NotBlank @Size(max = 80) String name,
                        @NotBlank @Size(max = 80) String lineName) {
        Registration {
            if (code != null) code = code.strip();
            if (name != null) name = name.strip();
            if (lineName != null) lineName = lineName.strip();
        }
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, String> register(@RequestHeader(value = "Authorization", required = false) String header,
                                 @RequestBody @Valid Registration input) {
        if (!access.role(header).equals("ADMIN")) throw new ApiError(403, "FORBIDDEN", "仅管理员可登记");
        String code = input.code().toUpperCase(Locale.ROOT);
        String id = UUID.randomUUID().toString();
        String token = Access.issueToken();
        try {
            db.sql("INSERT INTO host(id, code, name, line_name, ingest_hash) VALUES (?, ?, ?, ?, ?)")
                    .params(id, code, input.name(), input.lineName(), Access.hash(token)).update();
        } catch (DuplicateKeyException e) {
            throw new ApiError(409, "CODE_EXISTS", "工控机编码已登记");
        }
        return Map.of("hostId", id, "code", code, "ingestToken", token);
    }

    record Program(@NotNull @Pattern(regexp="[A-Za-z0-9_-]{1,32}") String code,
                   @NotBlank @Size(max=80) String name) {
        Program {
            if (code != null) code = code.strip();
            if (name != null) name = name.strip();
        }
    }

    @PostMapping("/{hostId}/collectors")
    @ResponseStatus(HttpStatus.CREATED)
    @org.springframework.transaction.annotation.Transactional
    Map<String,String> registerCollector(@RequestHeader(value="Authorization",required=false) String header,
                                         @PathVariable UUID hostId, @Valid @RequestBody Program input) {
        if (!access.role(header).equals("ADMIN")) throw new ApiError(403,"FORBIDDEN","仅管理员可登记");
        db.sql("SELECT id FROM host WHERE id=? FOR UPDATE").param(hostId.toString()).query(String.class).optional()
                .orElseThrow(() -> new ApiError(404,"NOT_FOUND","未找到工控机"));
        String id = UUID.randomUUID().toString();
        String code = input.code().toUpperCase(Locale.ROOT);
        String token = Access.issueToken();
        try {
            db.sql("INSERT INTO collector(id,host_id,code,name,ingest_hash) VALUES(?,?,?,?,?)")
                    .params(id,hostId.toString(),code,input.name(),Access.hash(token)).update();
        } catch (DuplicateKeyException ex) {
            throw new ApiError(409,"CODE_EXISTS","该工控机已登记此采集程序编码");
        }
        return Map.of("collectorId",id,"hostId",hostId.toString(),"code",code,"ingestToken",token);
    }

    record Collector(String collectorId,String code,String name,String state,Instant lastHeartbeatAt,
                     int recoveryHeartbeatCount,List<String> activeAlertIds,List<String> effectivePauses,
                     String dataState, Instant lastLiveSampledAt, Instant lastLiveReceivedAt) {}

    private List<Collector> collectors(UUID hostId) {
        return db.sql("""
                SELECT c.*, a.id AS alert_id,a.first_at,a.second_at,
                       da.id AS data_alert_id,s.sampled_at,s.received_at,hp.id AS parent_pause,cp.id AS direct_pause,
                   CASE WHEN hp.id IS NOT NULL OR cp.id IS NOT NULL THEN 'PAUSED'
                        WHEN c.last_heartbeat IS NULL THEN 'PENDING' WHEN mr.waiting THEN 'RESUMING'
                        WHEN c.unconfirmed THEN 'UNCONFIRMED'
                        WHEN c.resume_since>c.last_heartbeat THEN 'RESUMING' WHEN a.id IS NULL THEN 'ONLINE'
                        WHEN a.first_at IS NULL THEN 'OFFLINE' ELSE 'RECOVERING' END AS state
                FROM collector c LEFT JOIN collector_alert a ON a.active_collector=c.id
                LEFT JOIN collector_sampling s ON s.collector_id=c.id
                LEFT JOIN data_stale_alert da ON da.active_collector=c.id
                LEFT JOIN monitoring_pause hp ON hp.subject_type='HOST' AND hp.active_subject=c.host_id
                LEFT JOIN monitoring_pause cp ON cp.subject_type='COLLECTOR' AND cp.active_subject=c.id
                LEFT JOIN monitoring_resume mr ON mr.subject_type='COLLECTOR' AND mr.subject_id=c.id
                WHERE c.host_id=? ORDER BY c.code
                """).param(hostId.toString()).query((rs,n) -> {
                    var last = rs.getObject("last_heartbeat",LocalDateTime.class);
                    var heartbeatAlert = rs.getString("alert_id");
                    var dataAlert = rs.getString("data_alert_id");
                    String state = rs.getString("state");
                    var sampledAt = rs.getObject("sampled_at",LocalDateTime.class);
                    var receivedAt = rs.getObject("received_at",LocalDateTime.class);
                    String dataState = switch (state) {
                        case "PENDING" -> "PENDING";
                        case "PAUSED" -> "PAUSED";
                        case "ONLINE" -> dataAlert != null ? "STALE" : sampledAt == null ? "PENDING" : "FRESH";
                        default -> "UNOBSERVABLE";
                    };
                    return new Collector(rs.getString("id"),rs.getString("code"),rs.getString("name"),state,
                            last == null ? null : last.toInstant(ZoneOffset.UTC),
                            recoveryCount(rs),
                            ids(heartbeatAlert,dataAlert), ids(rs.getString("parent_pause"),rs.getString("direct_pause")),
                            dataState,
                            sampledAt == null ? null : sampledAt.toInstant(ZoneOffset.UTC),
                            receivedAt == null ? null : receivedAt.toInstant(ZoneOffset.UTC));
                }).list();
    }

    record Host(String hostId, String code, String name, String lineName, String state,
                Instant lastHeartbeatAt, int collectorCount, int activeAlertCount, int recoveryHeartbeatCount,
                List<String> effectivePauses, List<String> activeAlertIds) {}

    private static final String STATE = """
            CASE WHEN hp.id IS NOT NULL THEN 'PAUSED' WHEN h.last_heartbeat IS NULL THEN 'PENDING'
                 WHEN mr.waiting THEN 'RESUMING' WHEN a.id IS NULL THEN 'ONLINE'
                 WHEN a.first_at IS NULL THEN 'OFFLINE' ELSE 'RECOVERING' END
            """;
    private static final String SOURCE = """
             FROM host h LEFT JOIN host_alert a ON a.active_host=h.id AND a.alert_type='HOST_HEARTBEAT_LOST'
             LEFT JOIN monitoring_pause hp ON hp.subject_type='HOST' AND hp.active_subject=h.id
             LEFT JOIN monitoring_resume mr ON mr.subject_type='HOST' AND mr.subject_id=h.id
            """;
    private static final String COLUMNS = """
            SELECT h.*,a.id AS alert_id,a.first_at,a.second_at,hp.id AS direct_pause,
              (SELECT COUNT(*) FROM collector c WHERE c.host_id=h.id) AS collector_count,
              (SELECT COUNT(*) FROM collector c JOIN collector_alert ca ON ca.active_collector=c.id WHERE c.host_id=h.id) AS child_alert_count,
              (SELECT COUNT(*) FROM collector c JOIN data_stale_alert da ON da.active_collector=c.id WHERE c.host_id=h.id) AS data_alert_count,
            """ + STATE + " AS state";
    private static List<String> ids(String... values) {
        return java.util.Arrays.stream(values).filter(Objects::nonNull).toList();
    }

    private static int recoveryCount(java.sql.ResultSet rs) throws java.sql.SQLException {
        return rs.getObject("second_at") != null ? 2 : rs.getObject("first_at") != null ? 1 : 0;
    }

    private static final RowMapper<Host> ROW = (rs, index) -> {
        var time = rs.getObject("last_heartbeat", LocalDateTime.class);
        return new Host(rs.getString("id"), rs.getString("code"), rs.getString("name"), rs.getString("line_name"),
                rs.getString("state"), time == null ? null : time.toInstant(ZoneOffset.UTC),
                rs.getInt("collector_count"), rs.getInt("child_alert_count") + rs.getInt("data_alert_count") + (rs.getString("alert_id") == null ? 0 : 1),
                recoveryCount(rs),
                ids(rs.getString("direct_pause")), ids(rs.getString("alert_id")));
    };

    @org.springframework.transaction.annotation.Transactional(readOnly=true)
    @GetMapping("/{hostId}")
    Map<String, Object> detail(@RequestHeader(value = "Authorization", required = false) String header,
                               @PathVariable UUID hostId) {
        access.requireWorkshopViewer(header);
        Host host = db.sql(COLUMNS + SOURCE + " WHERE h.id=?").param(hostId.toString()).query(ROW).optional()
                .orElseThrow(() -> new ApiError(404, "NOT_FOUND", "未找到工控机"));
        return Map.of("host", host, "collectors", collectors(hostId), "pauses", pauses.history(hostId.toString()));
    }

    @GetMapping
    Map<String, Object> list(@RequestHeader(value = "Authorization", required = false) String header,
                             @RequestParam(defaultValue = "") String keyword,
                             @RequestParam(defaultValue = "") String state,
                             @RequestParam(defaultValue = "1") int page,
                             @RequestParam(defaultValue = "20") int size) {
        access.requireWorkshopViewer(header);
        if (page < 1) throw ApiError.field("page", "页码至少为 1");
        if (size < 1 || size > 100) throw ApiError.field("size", "每页数量应在 1 到 100 之间");
        if (!Set.of("", "PENDING", "ONLINE", "OFFLINE", "RECOVERING", "PAUSED", "RESUMING").contains(state)) throw ApiError.field("state", "未知监控状态");
        String where = SOURCE + " WHERE (LOCATE(:q,code)>0 OR LOCATE(:q,name)>0 OR LOCATE(:q,line_name)>0)"
                + " AND (:state='' OR " + STATE + "=:state)";
        var total = db.sql("SELECT COUNT(*)" + where).param("state", state).param("q", keyword.strip()).query(Long.class).single();
        var items = db.sql(COLUMNS + where + " ORDER BY code LIMIT :limit OFFSET :offset").param("state", state)
                .param("q", keyword.strip()).param("limit", size).param("offset", (page - 1L) * size).query(ROW).list();
        return Map.of("items", items, "page", page, "size", size, "total", total);
    }
}
