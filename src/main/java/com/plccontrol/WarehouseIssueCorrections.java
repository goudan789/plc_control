package com.plccontrol;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.plccontrol.WarehouseAccess.ACTOR;
import static com.plccontrol.WarehouseAccess.ISSUE_CORRECTIONS;
import static com.plccontrol.WarehouseAccess.PRINCIPAL;
import static com.plccontrol.WarehouseMaterialRequests.*;

@RestController
@RequestMapping(ISSUE_CORRECTIONS)
class WarehouseIssueCorrections {
    private record Application(long version, String requestId, String reason) {
        static Application read(JsonNode body) {
            PlanDraft.requireObject(body, Set.of("version", "requestId", "reason"), "");
            return new Application(PlanDraft.readVersion(body, true), PlanDraft.readId(body, "requestId", "", true).toString(),
                    PlanDraft.text(body, "reason", "", 500, true));
        }
    }

    private enum Decision { APPROVE, REJECT }

    private record Review(long version, String requestId, Decision decision, String reason) {
        static Review read(JsonNode body) {
            PlanDraft.requireObject(body, Set.of("version", "requestId", "reason", "decision"), "");
            var decision = switch (PlanDraft.text(body, "decision", "", 12, true)) {
                case "APPROVE" -> Decision.APPROVE;
                case "REJECT" -> Decision.REJECT;
                default -> throw ApiError.field("decision", "请选择通过或驳回");
            };
            return new Review(PlanDraft.readVersion(body, true), PlanDraft.readId(body, "requestId", "", true).toString(),
                    decision, PlanDraft.text(body, "reason", "", 500, true));
        }
    }

    private final JdbcClient db;
    private final WarehouseLedger ledger;
    private final WarehouseMaterialRequests requests;

    WarehouseIssueCorrections(JdbcClient db, WarehouseLedger ledger, WarehouseMaterialRequests requests) {
        this.db = db;
        this.ledger = ledger;
        this.requests = requests;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Detail submit(@PathVariable UUID issueId, @RequestAttribute(ACTOR) String actor, @RequestBody JsonNode body) {
        var input = Application.read(body);
        String action = "REQUEST_ISSUE_CORRECTION";
        String id = issueId.toString();
        ledger.lock();
        return ledger.replay(actor, action, id, input.requestId(), input, Detail.class).orElseGet(() -> {
            var request = requests.findRequestByIssueId(id);
            requests.requireVersion(request, input.version());
            var issue = requests.issueForCorrection(request, id);
            requireCorrectable(request, issue);
            if (issue.corrections().stream().anyMatch(correction -> correction.status() == CorrectionStatus.PENDING)) {
                throw new ApiError(409, "ISSUE_CORRECTION_PENDING", "本次发料已有待审核的更正");
            }
            db.sql("""
                    INSERT INTO warehouse_issue_correction(id, issue_id, status, reason, requested_by, requested_at)
                    VALUES (?, ?, 'PENDING', ?, ?, UTC_TIMESTAMP(6))
                    """).params(UUID.randomUUID().toString(), id, input.reason(), actor).update();
            var detail = requests.recordCorrection(request, Map.of(), "CORRECTION_REQUESTED", actor, input.reason());
            return ledger.remember(actor, action, id, input.requestId(), input, detail);
        });
    }

    @PostMapping("/{correctionId}/review")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Detail review(@PathVariable UUID issueId, @PathVariable UUID correctionId, @RequestAttribute(PRINCIPAL) Access.Principal principal,
                  @RequestBody JsonNode body) {
        var input = Review.read(body);
        String action = "REVIEW_ISSUE_CORRECTION";
        String id = correctionId.toString();
        String issueKey = issueId.toString();
        String actor = principal.userId();
        ledger.lock();
        var request = requests.findRequestByIssueId(issueKey);
        var issue = requests.issueForCorrection(request, issueKey);
        var correction = issue.corrections().stream().filter(item -> item.correctionId().equals(id)).findFirst()
                .orElseThrow(() -> new ApiError(404, "ISSUE_CORRECTION_NOT_FOUND", "找不到该发料单的更正申请"));
        if (correction.requestedBy().equals(actor)) {
            throw new ApiError(403, "ISSUE_CORRECTION_SELF_REVIEW", "更正申请须由另一账号审核");
        }
        var result = ledger.replay(actor, action, id, input.requestId(), input, Detail.class).orElseGet(() -> {
            if (correction.status() != CorrectionStatus.PENDING) {
                throw new ApiError(409, "ISSUE_CORRECTION_NOT_PENDING", "本次更正已处理").with("status", correction.status());
            }
            requests.requireVersion(request, input.version());
            boolean approved = input.decision() == Decision.APPROVE;
            var reversed = approved ? reverse(request, issue, id, actor) : Map.<String, BigDecimal>of();
            db.sql("""
                    UPDATE warehouse_issue_correction SET status = ?, review_reason = ?, reviewed_by = ?, reviewed_at = UTC_TIMESTAMP(6)
                    WHERE id = ?
                    """).params(approved ? "APPROVED" : "REJECTED", input.reason(), actor, id).update();
            var detail = requests.recordCorrection(request, reversed, approved ? "CORRECTION_APPROVED" : "CORRECTION_REJECTED",
                    actor, input.reason());
            return ledger.remember(actor, action, id, input.requestId(), input, detail);
        });
        return correctionReviewDetail(result, principal);
    }

    private Map<String, BigDecimal> reverse(Request request, Issue issue, String correctionId, String actor) {
        requireCorrectable(request, issue);
        var reversed = new HashMap<String, BigDecimal>();
        for (var allocation : issue.allocations()) {
            var amount = new BigDecimal(allocation.quantity());
            String movement;
            try {
                movement = ledger.reverseMaterialIssue(correctionId, allocation.batchId(), allocation.locationId(), amount, actor);
            } catch (ApiError error) {
                throw error.with("batchId", allocation.batchId()).with("locationCode", allocation.locationCode())
                        .with("issueAllocationId", allocation.allocationId());
            }
            db.sql("""
                    INSERT INTO warehouse_issue_correction_movement(correction_id, allocation_id, movement_id) VALUES (?, ?, ?)
                    """).params(correctionId, allocation.allocationId(), movement).update();
            reversed.merge(allocation.requestLineId(), amount, BigDecimal::add);
        }
        return reversed;
    }

    private static void requireCorrectable(Request request, Issue issue) {
        if (issue.reversed()) throw new ApiError(409, "MATERIAL_ISSUE_REVERSED", "原发料已冲销");
        if (request.status() == Status.REMAINDER_CLOSED) {
            throw new ApiError(409, "ISSUE_REQUEST_REMAINDER_CLOSED", "领料余量已结清，不能冲销原发料");
        }
        if (!issue.returns().isEmpty()) {
            throw new ApiError(409, "ISSUE_ALREADY_RETURNED", "原发料已有实际退料，不能办理整笔更正");
        }
    }
}
