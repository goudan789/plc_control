package com.plccontrol;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
class WarehouseRequestScope {
    private final JdbcClient db;

    WarehouseRequestScope(JdbcClient db) {
        this.db = db;
    }

    String department(Access.Principal principal) {
        if (principal.hasRole(Access.WAREHOUSE_KEEPER)) return null;
        return db.sql("SELECT department FROM warehouse_requester_department WHERE user_id = ?")
                .param(principal.userId()).query(String.class).optional()
                .orElseThrow(() -> new ApiError(403, "REQUESTER_DEPARTMENT_REQUIRED", "该账号尚未分配领料车间"));
    }

    List<String> departments(String ownDepartment) {
        return ownDepartment == null ? db.sql("SELECT name FROM warehouse_department ORDER BY name").query(String.class).list()
                : List.of(ownDepartment);
    }

    String submissionDepartment(String requested, String ownDepartment) {
        if (ownDepartment != null) {
            if (!ownDepartment.equals(requested)) throw new ApiError(403, "FORBIDDEN", "只能为本人所属车间申请领料");
            return ownDepartment;
        }
        return db.sql("SELECT name FROM warehouse_department WHERE name = ?").param(requested).query(String.class).optional()
                .orElseThrow(() -> ApiError.field("department", "请选择已登记的领料车间"));
    }
}
