package com.plccontrol;

import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static com.plccontrol.PlanDraft.*;

record ReceiptDraft(String deliveryNo, LocalDateTime arrivedAt, List<Line> lines, Long version) {
    record Allocation(String planLineId, BigDecimal quantity) {}
    record Line(String contractLineId, BigDecimal weighedQuantity, BigDecimal acceptedQuantity,
                BigDecimal returnedQuantity, Integer acceptedCoilCount, String returnReason, List<Allocation> allocations) {}

    static ReceiptDraft read(JsonNode body, boolean editing) {
        requireObject(body, Set.of("deliveryNo", "arrivedAt", "lines", "version"), "");
        if (!editing && body.hasNonNull("version")) throw ApiError.field("version", "新批次由系统生成版本");
        Long version = readVersion(body, editing);
        String deliveryNo = text(body, "deliveryNo", "", 64, true);
        var arrivedAt = arrivedAt(body);
        var rows = body.path("lines");
        if (!rows.isArray() || rows.isEmpty() || rows.size() > 100) throw ApiError.field("lines", "请填写 1 到 100 条到货明细");
        var lines = new ArrayList<Line>(rows.size());
        var seen = new HashSet<String>();
        for (int index = 0; index < rows.size(); index++) {
            var row = rows.get(index);
            String path = "lines[" + index + "].";
            requireObject(row, Set.of("contractLineId", "weighedQuantity", "acceptedQuantity", "returnedQuantity",
                    "acceptedCoilCount", "returnReason", "allocations"), path);
            String lineId = readId(row, "contractLineId", path, true).toString();
            if (!seen.add(lineId)) throw ApiError.field(path + "contractLineId", "同一合同明细只能登记一次");
            lines.add(new Line(lineId, decimal(row, "weighedQuantity", path, true, true),
                    decimal(row, "acceptedQuantity", path, true, false), decimal(row, "returnedQuantity", path, true, false),
                    coils(row, path), text(row, "returnReason", path, 200, false), allocations(row, path)));
        }
        return new ReceiptDraft(deliveryNo, arrivedAt, lines, version);
    }

    private static LocalDateTime arrivedAt(JsonNode body) {
        String value = text(body, "arrivedAt", "", 40, true);
        try {
            var utc = OffsetDateTime.parse(value).withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
            if (utc.getYear() >= 1000 && utc.getYear() <= 9999) return utc.truncatedTo(ChronoUnit.MICROS);
        } catch (DateTimeParseException ignored) {
            // Report the same field error for malformed values and missing offsets.
        }
        throw ApiError.field("arrivedAt", "请填写有效的到货时间，须包含时区");
    }

    private static Integer coils(JsonNode row, String path) {
        var value = row.path("acceptedCoilCount");
        if (value.isMissingNode() || value.isNull()) return null;
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < 0) {
            throw ApiError.field(path + "acceptedCoilCount", "实收卷数须为非负整数");
        }
        return value.intValue();
    }

    private static List<Allocation> allocations(JsonNode row, String path) {
        var rows = row.path("allocations");
        if (!rows.isArray() || rows.size() > 100) throw ApiError.field(path + "allocations", "最多填写 100 条计划分配");
        var result = new ArrayList<Allocation>(rows.size());
        var seen = new HashSet<String>();
        for (int index = 0; index < rows.size(); index++) {
            String prefix = path + "allocations[" + index + "].";
            var part = rows.get(index);
            requireObject(part, Set.of("planLineId", "quantity"), prefix);
            String id = readId(part, "planLineId", prefix, true).toString();
            if (!seen.add(id)) throw ApiError.field(prefix + "planLineId", "同一计划明细只能分配一次");
            result.add(new Allocation(id, decimal(part, "quantity", prefix, true, true)));
        }
        return result;
    }
}
