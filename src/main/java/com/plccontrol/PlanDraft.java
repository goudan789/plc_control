package com.plccontrol;

import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

record PlanDraft(String department, String purpose, LocalDate neededOn, List<Line> lines, Long version) {
    private static final Set<String> DRAFT_FIELDS = Set.of("department", "purpose", "neededOn", "lines", "version");
    private static final Set<String> LINE_FIELDS = Set.of("planLineId", "materialCode", "materialName", "unit", "quantity",
            "material", "grade", "widthMm", "thicknessMm", "widthToleranceMm", "thicknessToleranceMm");
    private static final Pattern DECIMAL = Pattern.compile("[0-9]{1,12}(\\.[0-9]{1,3})?");

    record Line(UUID planLineId, String materialCode, String materialName, String unit, BigDecimal quantity,
                String material, String grade, BigDecimal widthMm, BigDecimal thicknessMm,
                BigDecimal widthToleranceMm, BigDecimal thicknessToleranceMm) {}

    record Submit(long version, UUID requestId) {
        static Submit read(JsonNode body) {
            requireObject(body, Set.of("version", "requestId"), "");
            return new Submit(readVersion(body, true), readId(body, "requestId", "", true));
        }
    }

    record ReviewInput(long version, UUID requestId, PurchasePlans.Decision decision, String reason) {
        static ReviewInput read(JsonNode body) {
            requireObject(body, Set.of("version", "requestId", "decision", "reason"), "");
            String choice = text(body, "decision", "", 12, true);
            var decision = switch (choice) {
                case "APPROVE" -> PurchasePlans.Decision.APPROVE;
                case "REJECT" -> PurchasePlans.Decision.REJECT;
                default -> throw ApiError.field("decision", "请选择通过或驳回");
            };
            return new ReviewInput(readVersion(body, true), readId(body, "requestId", "", true), decision,
                    text(body, "reason", "", 200, decision == PurchasePlans.Decision.REJECT));
        }
    }

    static PlanDraft read(JsonNode body, boolean editing) {
        requireObject(body, DRAFT_FIELDS, "");
        if (!editing && body.hasNonNull("version")) throw ApiError.field("version", "新计划由系统生成版本");
        Long version = readVersion(body, editing);
        String department = text(body, "department", "", 120, true);
        String purpose = text(body, "purpose", "", 500, true);
        LocalDate neededOn = date(body);
        var items = body.get("lines");
        if (items == null || !items.isArray() || items.isEmpty() || items.size() > 100) {
            throw ApiError.field("lines", "请填写 1 到 100 条物料明细");
        }
        var lines = new ArrayList<Line>(items.size());
        for (int index = 0; index < items.size(); index++) {
            var row = items.get(index);
            String prefix = "lines[" + index + "].";
            requireObject(row, LINE_FIELDS, prefix);
            UUID id = readId(row, "planLineId", prefix, false);
            if (!editing && id != null) throw ApiError.field(prefix + "planLineId", "新明细由系统生成标识");
            lines.add(new Line(id, text(row, "materialCode", prefix, 64, true), text(row, "materialName", prefix, 120, true),
                    text(row, "unit", prefix, 20, true), decimal(row, "quantity", prefix, true, true),
                    text(row, "material", prefix, 80, false), text(row, "grade", prefix, 80, false),
                    decimal(row, "widthMm", prefix, false, true), decimal(row, "thicknessMm", prefix, false, true),
                    decimal(row, "widthToleranceMm", prefix, false, false),
                    decimal(row, "thicknessToleranceMm", prefix, false, false)));
        }
        return new PlanDraft(department, purpose, neededOn, lines, version);
    }

    private static void requireObject(JsonNode body, Set<String> fields, String prefix) {
        if (!body.isObject()) {
            throw ApiError.field(prefix.isEmpty() ? "body" : prefix.substring(0, prefix.length() - 1), "须为 JSON 对象");
        }
        body.fieldNames().forEachRemaining(field -> {
            if (!fields.contains(field)) throw ApiError.field(prefix + field, "未知字段");
        });
    }

    private static String text(JsonNode body, String field, String prefix, int limit, boolean required) {
        var value = body.path(field);
        if (!value.isMissingNode() && !value.isNull() && !value.isTextual()) throw ApiError.field(prefix + field, "须为文本");
        String text = Suppliers.clean(value.textValue());
        if (text == null && required) throw ApiError.field(prefix + field, "请填写此字段");
        if (text != null && text.length() > limit) throw ApiError.field(prefix + field, "最多 " + limit + " 字符");
        return text;
    }

    private static Long readVersion(JsonNode body, boolean required) {
        var value = body.path("version");
        if (!required && (value.isMissingNode() || value.isNull())) return null;
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 1) {
            throw ApiError.field("version", "版本须为正整数");
        }
        return value.longValue();
    }

    private static UUID readId(JsonNode body, String field, String prefix, boolean required) {
        String value = text(body, field, prefix, 36, required);
        if (value == null) return null;
        try {
            UUID id = UUID.fromString(value);
            if (id.toString().equalsIgnoreCase(value)) return id;
        } catch (IllegalArgumentException ignored) {
            // Report the same field error for all invalid IDs.
        }
        throw ApiError.field(prefix + field, "须为有效 UUID");
    }

    private static LocalDate date(JsonNode body) {
        String value = text(body, "neededOn", "", 10, true);
        try {
            LocalDate date = LocalDate.parse(value);
            if (date.getYear() >= 1000 && date.toString().equals(value)) return date;
        } catch (DateTimeParseException ignored) {
            // A well-formed but nonexistent date is also a field error.
        }
        throw ApiError.field("neededOn", "请填写有效日期，格式为 YYYY-MM-DD");
    }

    private static BigDecimal decimal(JsonNode body, String field, String prefix, boolean required, boolean positive) {
        var value = body.path(field);
        if (!required && (value.isMissingNode() || value.isNull())) return null;
        String decimal = value.isTextual() ? value.textValue() : !required && value.isNumber() ? value.asText() : "";
        if (!DECIMAL.matcher(decimal).matches()) throw ApiError.field(prefix + field, "请填写最多三位小数的十进制数量");
        var result = new BigDecimal(decimal);
        if (positive && result.signum() == 0) throw ApiError.field(prefix + field, "必须大于零");
        return result;
    }
}
