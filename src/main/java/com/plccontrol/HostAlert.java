package com.plccontrol;

import java.time.*;
import java.util.*;

record HostAlert(String id, String hostId, Instant lastValidAt, Instant detectedAt,
                 String recoverySession, Instant firstAt, Instant secondAt, Instant recoveredAt) {
    static final String TYPE = "HOST_HEARTBEAT_LOST";
    static final org.springframework.jdbc.core.RowMapper<HostAlert> ROW = (rs, row) ->
            new HostAlert(rs.getString("id"), rs.getString("host_id"), timestamp(rs,"last_valid_at"),
                    timestamp(rs,"detected_at"), rs.getString("recovery_session"), timestamp(rs,"first_at"),
                    timestamp(rs,"second_at"), timestamp(rs,"recovered_at"));

    private static Instant timestamp(java.sql.ResultSet rs, String field) throws java.sql.SQLException {
        var value = rs.getObject(field, LocalDateTime.class);
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }
    Instant lastCounted() { return secondAt != null ? secondAt : firstAt; }
    Map<String, Object> details() {
        var result = new LinkedHashMap<String, Object>();
        result.put("alertId", id);
        result.put("type", TYPE);
        result.put("status", recoveredAt == null ? "ACTIVE" : "RECOVERED");
        result.put("subjectType", "HOST");
        result.put("subjectId", hostId);
        result.put("detectedAt", detectedAt);
        result.put("recoveredAt", recoveredAt);
        result.put("triggerEvidence", Map.of("lastHeartbeatAt", lastValidAt));
        var times = java.util.stream.Stream.of(firstAt, secondAt, recoveredAt).filter(Objects::nonNull).toList();
        result.put("recoveryEvidence", times.isEmpty() ? Map.of("heartbeatTimes", times)
                : Map.of("heartbeatTimes", times, "sessionId", recoverySession));
        result.put("pauseIds", List.of());
        result.put("workOrderId", null);
        return result;
    }
}
