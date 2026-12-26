package com.plccontrol;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.*;
import java.util.*;

@RestController
class Access {
    static final String PURCHASE_BUYER = "PURCHASE_BUYER";
    static final String PURCHASE_REVIEWER = "PURCHASE_REVIEWER";
    static final String PURCHASE_RECEIVER = "PURCHASE_RECEIVER";
    static final String WAREHOUSE_KEEPER = "WAREHOUSE_KEEPER";
    static final String WAREHOUSE_COUNT_REVIEWER = "COUNT_REVIEWER";
    static final String ISSUE_CORRECTION_REVIEWER = "ISSUE_REVIEWER";
    static final String WAREHOUSE_REQUESTER = "WAREHOUSE_REQUESTER";
    private static final Map<String, String> REQUESTER_DEPARTMENTS = Map.of(
            "press1", "冲压车间", "press2", "冲压车间", "machining1", "机加工车间");
    private static final List<String> ADMIN_ROLES = List.of("ADMIN", "DUTY", "REPAIR", PURCHASE_BUYER,
            PURCHASE_REVIEWER, PURCHASE_RECEIVER, WAREHOUSE_KEEPER, WAREHOUSE_COUNT_REVIEWER, ISSUE_CORRECTION_REVIEWER);
    private static final Set<String> WORKSHOP_ROLES = Set.of("ADMIN", "DUTY", "REPAIR");
    private static final SecureRandom RANDOM = new SecureRandom();
    private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder();
    private final JdbcClient db;

    Access(JdbcClient db) {
        this.db = db;
    }

    @Bean
    ApplicationRunner bootstrapUsers(@Value("${workshop.initial-password}") String password,
                                     @Value("${workshop.purchase-initial-password}") String purchasePassword,
                                     @Value("${workshop.warehouse-initial-password}") String warehousePassword,
                                     @Value("${workshop.count-reviewer-initial-password}") String countReviewerPassword,
                                     @Value("${workshop.issue-correction-reviewer-initial-password}") String issueCorrectionReviewerPassword,
                                     @Value("${workshop.material-requester-initial-password}") String materialRequesterPassword,
                                     TransactionTemplate tx) {
        return args -> tx.executeWithoutResult(status -> {
            Set<String> existing = db.sql("SELECT username FROM workshop_user").query(String.class).set();
            if (existing.isEmpty()) {
                seedUsers(Map.of("admin", "ADMIN", "duty", "DUTY", "repair1", "REPAIR", "repair2", "REPAIR"),
                        existing, password, "WORKSHOP_INITIAL_PASSWORD");
            }
            if (!purchasePassword.isBlank()) {
                seedUsers(Map.of("buyer", PURCHASE_BUYER, "reviewer", PURCHASE_REVIEWER, "receiver", PURCHASE_RECEIVER),
                        existing, purchasePassword, "WORKSHOP_PURCHASE_INITIAL_PASSWORD");
            }
            if (!warehousePassword.isBlank()) {
                seedUsers(Map.of("keeper", WAREHOUSE_KEEPER), existing, warehousePassword, "WORKSHOP_WAREHOUSE_INITIAL_PASSWORD");
            }
            if (!countReviewerPassword.isBlank()) {
                seedUsers(Map.of("count-reviewer", WAREHOUSE_COUNT_REVIEWER), existing, countReviewerPassword,
                        "WORKSHOP_COUNT_REVIEWER_INITIAL_PASSWORD");
            }
            if (!issueCorrectionReviewerPassword.isBlank()) {
                seedUsers(Map.of("issue-reviewer", ISSUE_CORRECTION_REVIEWER), existing, issueCorrectionReviewerPassword,
                        "WORKSHOP_ISSUE_CORRECTION_REVIEWER_INITIAL_PASSWORD");
            }
            if (!materialRequesterPassword.isBlank()) {
                var roles = new HashMap<String, String>();
                REQUESTER_DEPARTMENTS.keySet().forEach(name -> roles.put(name, WAREHOUSE_REQUESTER));
                seedUsers(roles, existing, materialRequesterPassword, "WORKSHOP_MATERIAL_REQUESTER_INITIAL_PASSWORD");
                REQUESTER_DEPARTMENTS.forEach((name, department) -> db.sql("""
                        INSERT IGNORE INTO warehouse_requester_department(user_id, department)
                        SELECT id, ? FROM workshop_user WHERE username = ? AND user_role = ?
                        """).params(department, name, WAREHOUSE_REQUESTER).update());
            }
        });
    }

    private void seedUsers(Map<String, String> roles, Set<String> existing, String password, String setting) {
        if (existing.containsAll(roles.keySet())) return;
        if (password.isBlank() || password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new IllegalStateException("Set " + setting + " (1-72 bytes) to initialize accounts");
        }
        roles.forEach((name, role) -> {
            if (!existing.contains(name)) {
                db.sql("""
                        INSERT IGNORE INTO workshop_user(id, username, password_hash, user_role) VALUES (?, ?, ?, ?)
                        """).params(UUID.randomUUID().toString(), name, passwords.encode(password), role).update();
            }
        });
    }

    static String issueToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static String hash(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    static String bearerHash(String header) {
        if (header == null || !header.startsWith("Bearer ")) throw ApiError.unauthorized();
        return hash(header.substring(7));
    }

    record Credentials(@NotBlank String username, @NotBlank String password) {}
    record Account(String id, String passwordHash, String userRole) {}

    @PostMapping("/api/v1/auth/login")
    Map<String, Object> login(@RequestBody @Valid Credentials input) {
        var user = db.sql("SELECT id, password_hash, user_role FROM workshop_user WHERE username=?")
                .param(input.username()).query(Account.class).optional().orElseThrow(ApiError::unauthorized);
        if (input.password().getBytes(StandardCharsets.UTF_8).length > 72
                || !passwords.matches(input.password(), user.passwordHash())) throw ApiError.unauthorized();
        String token = issueToken();
        Instant expires = Instant.now().plus(Duration.ofHours(8));
        db.sql("DELETE FROM access_session WHERE expires_at <= UTC_TIMESTAMP(6)").update();
        db.sql("INSERT INTO access_session(token_hash, user_id, expires_at) VALUES (?, ?, ?)")
                .params(hash(token), user.id(), LocalDateTime.ofInstant(expires, ZoneOffset.UTC)).update();
        return Map.of("userId", user.id(), "roles", new Principal(user.id(), user.userRole()).roles(),
                "accessToken", token, "expiresAt", expires);
    }

    record Principal(String userId, String userRole) {
        List<String> roles() {
            return "ADMIN".equals(userRole) ? ADMIN_ROLES : List.of(userRole);
        }

        boolean hasRole(String role) {
            return roles().contains(role);
        }
    }

    String role(String header) {
        return principal(header).userRole();
    }

    void requireWorkshopViewer(String header) {
        if (!WORKSHOP_ROLES.contains(role(header))) throw new ApiError(403, "FORBIDDEN", "仅运维角色可查看");
    }

    Principal principal(String header) {
        return db.sql("""
                SELECT u.id AS user_id,u.user_role FROM access_session s JOIN workshop_user u ON u.id = s.user_id
                WHERE s.token_hash = ? AND s.expires_at > UTC_TIMESTAMP(6)
                """).param(bearerHash(header)).query(Principal.class).optional().orElseThrow(ApiError::unauthorized);
    }
}
