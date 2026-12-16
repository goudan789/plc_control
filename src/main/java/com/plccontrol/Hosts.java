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

    Hosts(JdbcClient db, Access access) {
        this.db = db;
        this.access = access;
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

    record Host(String hostId, String code, String name, String lineName, String state,
                Instant lastHeartbeatAt, int collectorCount, int activeAlertCount, int recoveryHeartbeatCount,
                List<String> effectivePauses, List<String> activeAlertIds) {}

    private static final String STATE = """
            CASE WHEN h.last_heartbeat IS NULL THEN 'PENDING' WHEN a.id IS NULL THEN 'ONLINE'
                 WHEN a.first_at IS NULL THEN 'OFFLINE' ELSE 'RECOVERING' END
            """;
    private static final String SOURCE = " FROM host h LEFT JOIN host_alert a ON a.active_host=h.id AND a.alert_type='HOST_HEARTBEAT_LOST'";
    private static final String COLUMNS = "SELECT h.*,a.id AS alert_id,a.first_at,a.second_at," + STATE + " AS state";
    private static final RowMapper<Host> ROW = (rs, index) -> {
        var time = rs.getObject("last_heartbeat", LocalDateTime.class);
        return new Host(rs.getString("id"), rs.getString("code"), rs.getString("name"), rs.getString("line_name"),
                rs.getString("state"), time == null ? null : time.toInstant(ZoneOffset.UTC),
                0, rs.getString("alert_id") == null ? 0 : 1,
                rs.getObject("second_at") != null ? 2 : rs.getObject("first_at") != null ? 1 : 0,
                List.of(), rs.getString("alert_id") == null ? List.of() : List.of(rs.getString("alert_id")));
    };

    @GetMapping("/{hostId}")
    Map<String, Object> detail(@RequestHeader(value = "Authorization", required = false) String header,
                               @PathVariable UUID hostId) {
        access.role(header);
        Host host = db.sql(COLUMNS + SOURCE + " WHERE h.id=?").param(hostId.toString()).query(ROW).optional()
                .orElseThrow(() -> new ApiError(404, "NOT_FOUND", "未找到工控机"));
        return Map.of("host", host, "collectors", List.of());
    }

    @GetMapping
    Map<String, Object> list(@RequestHeader(value = "Authorization", required = false) String header,
                             @RequestParam(defaultValue = "") String keyword,
                             @RequestParam(defaultValue = "") String state,
                             @RequestParam(defaultValue = "1") int page,
                             @RequestParam(defaultValue = "20") int size) {
        access.role(header);
        if (page < 1) throw ApiError.field("page", "页码至少为 1");
        if (size < 1 || size > 100) throw ApiError.field("size", "每页数量应在 1 到 100 之间");
        if (!Set.of("", "PENDING", "ONLINE", "OFFLINE", "RECOVERING").contains(state)) throw ApiError.field("state", "未知监控状态");
        String where = SOURCE + " WHERE (LOCATE(:q,code)>0 OR LOCATE(:q,name)>0 OR LOCATE(:q,line_name)>0)"
                + " AND (:state='' OR " + STATE + "=:state)";
        var total = db.sql("SELECT COUNT(*)" + where).param("state", state).param("q", keyword.strip()).query(Long.class).single();
        var items = db.sql(COLUMNS + where + " ORDER BY code LIMIT :limit OFFSET :offset").param("state", state)
                .param("q", keyword.strip()).param("limit", size).param("offset", (page - 1L) * size).query(ROW).list();
        return Map.of("items", items, "page", page, "size", size, "total", total);
    }
}
