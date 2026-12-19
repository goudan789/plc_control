package com.plccontrol;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/purchase/suppliers")
class Suppliers {
    private static final Set<String> VIEWERS = Set.of(Access.PURCHASE_BUYER, Access.PURCHASE_REVIEWER,
            Access.PURCHASE_RECEIVER);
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
    private final Access access;

    Suppliers(JdbcClient db, Access access) {
        this.db = db;
        this.access = access;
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
    Page list(@RequestHeader(value = "Authorization", required = false) String header,
              @RequestParam(required = false) String keyword, @RequestParam(required = false) String type,
              @RequestParam(required = false) Boolean active, @RequestParam(defaultValue = "1") int page,
              @RequestParam(defaultValue = "20") int size) {
        if (!VIEWERS.contains(access.role(header))) throw new ApiError(403, "FORBIDDEN", "仅采购角色可查看供应商档案");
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
    Supplier create(@RequestHeader(value = "Authorization", required = false) String header,
                    @Valid @RequestBody Input input) {
        requireBuyer(header);
        if (input.version() != null) throw ApiError.field("version", "登记供应商时无需填写版本");
        if (input.active() != null) throw ApiError.field("active", "新登记的供应商默认启用");
        String id = UUID.randomUUID().toString();
        try {
            withDetails("""
                    INSERT INTO purchase_supplier(id, code, name, type, credit_grade, contact_name, phone, address, note)
                    VALUES (:id, :code, :name, :type, :credit, :contact, :phone, :address, :note)
                    """, input).param("id", id).update();
        } catch (DuplicateKeyException error) {
            throw duplicateCode();
        }
        return read(id);
    }

    @PutMapping("/{supplierId}")
    @Transactional
    Supplier update(@RequestHeader(value = "Authorization", required = false) String header,
                    @PathVariable UUID supplierId, @Valid @RequestBody Input input) {
        requireBuyer(header);
        if (input.version() == null) throw ApiError.field("version", "请填写当前档案版本");
        if (input.active() == null) throw ApiError.field("active", "请选择启用状态");
        String id = supplierId.toString();
        int changed;
        try {
            changed = withDetails("""
                    UPDATE purchase_supplier
                    SET code = :code, name = :name, type = :type, credit_grade = :credit, contact_name = :contact,
                        phone = :phone, address = :address, note = :note, active = :active, version = version + 1
                    WHERE id = :id AND version = :version
                    """, input).param("id", id).param("active", input.active()).param("version", input.version()).update();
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

    private void requireBuyer(String header) {
        if (!Access.PURCHASE_BUYER.equals(access.role(header))) {
            throw new ApiError(403, "FORBIDDEN", "仅采购员可维护供应商档案");
        }
    }

    private static ApiError duplicateCode() {
        return new ApiError(409, "CODE_EXISTS", "供应商编码已登记").with("fields", Map.of("code", "该编码已被使用"));
    }

    private static String clean(String value) {
        if (value == null) return null;
        String cleaned = value.strip();
        return cleaned.isEmpty() ? null : cleaned;
    }
}
