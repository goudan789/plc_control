package com.plccontrol;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Validator;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/purchase/suppliers")
class Suppliers {
    private static final Set<String> INPUT_FIELDS = Set.of("code", "name", "type", "creditGrade", "contactName",
            "phone", "address", "note", "active", "version");
    private static final String FIELDS = """
            SELECT id AS supplier_id, code, name, type, active, credit_grade, contact_name, phone, address, note, version
            FROM purchase_supplier
            """;
    private static final String FILTERS = """
            WHERE (:keyword IS NULL OR LOCATE(:keyword, code) > 0 OR LOCATE(:keyword, name) > 0)
              AND (:type IS NULL OR type = :type)
              AND (:active IS NULL OR active = :active)
            """;

    private final JdbcClient db;
    private final Validator validator;

    Suppliers(JdbcClient db, Validator validator) {
        this.db = db;
        this.validator = validator;
    }

    record Input(@NotNull @Pattern(regexp = "[A-Za-z0-9_-]{1,32}") String code,
                 @NotBlank @Size(max = 120) String name, @NotBlank @Size(max = 40) String type,
                 @Size(max = 16) String creditGrade, @Size(max = 80) String contactName, @Size(max = 40) String phone,
                 @Size(max = 240) String address, @Size(max = 500) String note, Boolean active, @Positive Long version) {
        Input {
            code = clean(code);
            name = clean(name);
            type = clean(type);
            creditGrade = clean(creditGrade);
            contactName = clean(contactName);
            phone = clean(phone);
            address = clean(address);
            note = clean(note);
        }
    }

    record Supplier(String supplierId, String code, String name, String type, boolean active, String creditGrade,
                    String contactName, String phone, String address, String note, long version) {}

    record Page(List<Supplier> items, int page, int size, long total) {}

    @GetMapping
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Page list(@RequestParam(required = false) String keyword, @RequestParam(required = false) String type,
              @RequestParam(required = false) Boolean active, @RequestParam(defaultValue = "1") int page,
              @RequestParam(defaultValue = "20") int size) {
        if (page < 1) throw ApiError.field("page", "页码必须大于零");
        if (size < 1 || size > 100) throw ApiError.field("size", "每页条数须为 1 到 100");
        keyword = clean(keyword);
        type = clean(type);
        if (keyword != null && keyword.length() > 120) throw ApiError.field("keyword", "关键字最多 120 字符");
        if (type != null && type.length() > 40) throw ApiError.field("type", "供应商类型最多 40 字符");
        var items = filtered(FIELDS + FILTERS + " ORDER BY code LIMIT :limit OFFSET :offset", keyword, type, active)
                .param("limit", size).param("offset", (long) (page - 1) * size).query(Supplier.class).list();
        long total = filtered("SELECT COUNT(*) FROM purchase_supplier " + FILTERS, keyword, type, active)
                .query(Long.class).single();
        return new Page(items, page, size, total);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    Supplier create(@RequestAttribute(SupplierAccess.ACTOR) String actor, @RequestBody JsonNode body) {
        Input input = readInput(body);
        if (input.version() != null) throw ApiError.field("version", "登记供应商时无需填写版本");
        if (input.active() != null) throw ApiError.field("active", "新登记的供应商默认启用");
        String id = UUID.randomUUID().toString();
        try {
            withDetails("""
                    INSERT INTO purchase_supplier(id, code, name, type, credit_grade, contact_name, phone, address, note,
                                                  created_by, created_at, updated_by, updated_at)
                    VALUES (:id, :code, :name, :type, :credit, :contact, :phone, :address, :note,
                            :actor, UTC_TIMESTAMP(6), :actor, UTC_TIMESTAMP(6))
                    """, input).param("id", id).param("actor", actor).update();
        } catch (DuplicateKeyException error) {
            throw duplicateCode();
        }
        return read(id);
    }

    @PutMapping("/{supplierId}")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Supplier update(@RequestAttribute(SupplierAccess.ACTOR) String actor, @PathVariable UUID supplierId,
                    @RequestBody JsonNode body) {
        Input input = readInput(body);
        if (input.version() == null) throw ApiError.field("version", "请填写当前档案版本");
        if (input.active() == null) throw ApiError.field("active", "请选择启用状态");
        String id = supplierId.toString();
        int changed;
        try {
            changed = withDetails("""
                    UPDATE purchase_supplier
                    SET code = :code, name = :name, type = :type, credit_grade = :credit, contact_name = :contact,
                        phone = :phone, address = :address, note = :note, active = :active, version = version + 1,
                        updated_by = :actor, updated_at = UTC_TIMESTAMP(6)
                    WHERE id = :id AND version = :version
                    """, input).param("id", id).param("active", input.active()).param("version", input.version())
                    .param("actor", actor).update();
        } catch (DuplicateKeyException error) {
            throw duplicateCode();
        }
        var current = read(id);
        if (changed == 0) {
            throw new ApiError(409, "SUPPLIER_VERSION_CONFLICT", "档案已更新，请核对当前信息后重试")
                    .with("currentVersion", current.version());
        }
        return current;
    }

    private JdbcClient.StatementSpec filtered(String sql, String keyword, String type, Boolean active) {
        return db.sql(sql).param("keyword", keyword).param("type", type).param("active", active);
    }

    private JdbcClient.StatementSpec withDetails(String sql, Input input) {
        return db.sql(sql).param("code", input.code().toUpperCase(Locale.ROOT)).param("name", input.name()).param("type", input.type())
                .param("credit", input.creditGrade()).param("contact", input.contactName()).param("phone", input.phone())
                .param("address", input.address()).param("note", input.note());
    }

    private Supplier read(String id) {
        return db.sql(FIELDS + " WHERE id = :id").param("id", id).query(Supplier.class).optional()
                .orElseThrow(() -> new ApiError(404, "NOT_FOUND", "未找到供应商档案"));
    }

    private Input readInput(JsonNode body) {
        if (!body.isObject()) throw ApiError.field("body", "请求须为 JSON 对象");
        body.fieldNames().forEachRemaining(field -> {
            if (!INPUT_FIELDS.contains(field)) throw ApiError.field(field, "未知字段");
        });
        JsonNode active = body.get("active");
        if (active != null && !active.isNull() && !active.isBoolean()) throw ApiError.field("active", "启用状态须为布尔值");
        JsonNode version = body.get("version");
        if (version != null && !version.isNull() && (!version.isIntegralNumber() || !version.canConvertToLong())) {
            throw ApiError.field("version", "版本须为整数");
        }
        var input = new Input(text(body, "code"), text(body, "name"), text(body, "type"), text(body, "creditGrade"),
                text(body, "contactName"), text(body, "phone"), text(body, "address"), text(body, "note"),
                active == null || active.isNull() ? null : active.booleanValue(),
                version == null || version.isNull() ? null : version.longValue());
        var violations = validator.validate(input);
        if (!violations.isEmpty()) {
            var error = new ApiError(400, "INVALID_PARAMETERS", "请检查输入字段");
            violations.forEach(violation -> error.fields().put(violation.getPropertyPath().toString(), violation.getMessage()));
            throw error;
        }
        return input;
    }

    private static String text(JsonNode body, String field) {
        var value = body.get(field);
        if (value == null || value.isNull()) return null;
        if (!value.isTextual()) throw ApiError.field(field, "须为文本");
        return value.textValue();
    }

    private static ApiError duplicateCode() {
        return new ApiError(409, "CODE_EXISTS", "供应商编码已登记").with("fields", Map.of("code", "该编码已被使用"));
    }

    private static String clean(String value) {
        if (value == null) return null;
        int start = 0;
        int end = value.length();
        while (start < end && isSpace(value.charAt(start))) start++;
        while (end > start && isSpace(value.charAt(end - 1))) end--;
        return start == end ? null : value.substring(start, end);
    }

    private static boolean isSpace(char character) {
        return Character.isWhitespace(character) || Character.isSpaceChar(character) || character == '\uFEFF';
    }
}

@Configuration(proxyBeanMethods = false)
class SupplierAccess implements WebMvcConfigurer {
    static final String ACTOR = "purchaseSupplierActor";
    private static final Set<String> VIEWERS = Set.of(Access.PURCHASE_BUYER, Access.PURCHASE_REVIEWER,
            Access.PURCHASE_RECEIVER);
    private final Access access;

    SupplierAccess(Access access) {
        this.access = access;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                if (!(handler instanceof HandlerMethod method) || !Suppliers.class.isAssignableFrom(method.getBeanType())) {
                    return true;
                }
                var principal = access.principal(request.getHeader(HttpHeaders.AUTHORIZATION));
                boolean read = HttpMethod.GET.matches(request.getMethod()) || HttpMethod.HEAD.matches(request.getMethod());
                if (read && !VIEWERS.contains(principal.userRole())) {
                    throw new ApiError(403, "FORBIDDEN", "仅采购角色可查看供应商档案");
                }
                if (!read && !Access.PURCHASE_BUYER.equals(principal.userRole())) {
                    throw new ApiError(403, "FORBIDDEN", "仅采购员可维护供应商档案");
                }
                request.setAttribute(ACTOR, principal.userId());
                return true;
            }
        }).addPathPatterns("/api/v1/purchase/suppliers", "/api/v1/purchase/suppliers/*");
    }
}
