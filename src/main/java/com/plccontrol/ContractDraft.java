package com.plccontrol;

import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static com.plccontrol.PlanDraft.*;

record ContractDraft(String number, String supplierId, LocalDate signedOn, List<Line> lines, Long version) {
    record Allocation(String planLineId, BigDecimal quantity, Integer coilCount) {}
    record Line(String contractLineId, BigDecimal quantity, List<Allocation> allocations) {}

    List<String> planLineIds() {
        return lines.stream().flatMap(line -> line.allocations().stream()).map(Allocation::planLineId).distinct().toList();
    }

    static ContractDraft read(JsonNode body, boolean editing) {
        requireObject(body, Set.of("number", "supplierId", "signedOn", "lines", "version"), "");
        if (!editing && body.hasNonNull("version")) throw ApiError.field("version", "新合同由系统生成版本");
        Long version = readVersion(body, editing);
        String number = text(body, "number", "", 32, true);
        String supplier = readId(body, "supplierId", "", true).toString();
        LocalDate signedOn = date(body, "signedOn");
        var rows = requiredRows(body, "lines", "");
        var lines = new ArrayList<Line>(rows.size());
        int totalAllocations = 0;
        for (int index = 0; index < rows.size(); index++) {
            var row = rows.get(index);
            String path = "lines[" + index + "].";
            requireObject(row, Set.of("contractLineId", "quantity", "allocations"), path);
            UUID lineId = readId(row, "contractLineId", path, false);
            if (!editing && lineId != null) throw ApiError.field(path + "contractLineId", "新明细由系统生成标识");
            BigDecimal quantity = decimal(row, "quantity", path, true, true);
            var allocations = requiredRows(row, "allocations", path);
            totalAllocations += allocations.size();
            if (totalAllocations > 500) throw ApiError.field("lines", "每张合同最多填写 500 条计划分配");
            var assigned = new ArrayList<Allocation>(allocations.size());
            var seen = new HashSet<String>();
            BigDecimal sum = BigDecimal.ZERO;
            for (int position = 0; position < allocations.size(); position++) {
                var part = allocations.get(position);
                String prefix = path + "allocations[" + position + "].";
                requireObject(part, Set.of("planLineId", "quantity", "coilCount"), prefix);
                String planLine = readId(part, "planLineId", prefix, true).toString();
                if (!seen.add(planLine)) throw ApiError.field(prefix + "planLineId", "同一合同明细内请合并重复的计划分配");
                BigDecimal amount = decimal(part, "quantity", prefix, true, true);
                assigned.add(new Allocation(planLine, amount, coilCount(part, prefix)));
                sum = sum.add(amount);
            }
            if (sum.compareTo(quantity) != 0) throw ApiError.field(path + "quantity", "合同明细数量须等于计划分配合计");
            lines.add(new Line(lineId == null ? null : lineId.toString(), quantity, assigned));
        }
        return new ContractDraft(number, supplier, signedOn, lines, version);
    }

    private static JsonNode requiredRows(JsonNode parent, String name, String prefix) {
        var rows = parent.get(name);
        if (rows == null || !rows.isArray() || rows.isEmpty() || rows.size() > 100) {
            throw ApiError.field(prefix + name, "请填写 1 到 100 条记录");
        }
        return rows;
    }

    private static Integer coilCount(JsonNode body, String prefix) {
        var value = body.path("coilCount");
        if (value.isMissingNode() || value.isNull()) return null;
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < 1) {
            throw ApiError.field(prefix + "coilCount", "卷数须为正整数");
        }
        return value.intValue();
    }
}
