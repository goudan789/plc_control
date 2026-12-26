package com.plccontrol;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.HttpMethod.GET;
import static org.springframework.http.HttpMethod.POST;
import static org.springframework.http.HttpMethod.PUT;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"workshop.initial-password=integration-password", "workshop.count-reviewer-initial-password=integration-password",
                "workshop.material-requester-initial-password=integration-password",
                "workshop.issue-correction-reviewer-initial-password=integration-password",
                "workshop.scan.enabled=false", "spring.datasource.url=jdbc:mysql://127.0.0.1:${MYSQL_PORT:3306}/plc_control_opening_test?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"})
class WarehouseOpeningApiTest {
    private static final String OPENINGS = "/warehouse/opening-stocks";
    @Autowired TestRestTemplate client;
    @Autowired JdbcClient db;
    @Autowired WarehouseLedger ledger;
    @Autowired WarehouseTransfers transfers;
    @Autowired ObjectMapper json;
    @Autowired PlatformTransactionManager transactionManager;
    private String keeper;
    private String keeperId;

    @BeforeEach
    void startWithAnEmptyLedger() {
        assertThat(db.sql("SELECT DATABASE()").query(String.class).single()).isEqualTo("plc_control_opening_test");
        db.sql("DELETE FROM warehouse_issue_correction_movement").update();
        db.sql("DELETE FROM warehouse_issue_correction").update();
        db.sql("DELETE FROM warehouse_material_return_line").update();
        db.sql("DELETE FROM warehouse_material_return").update();
        db.sql("DELETE FROM warehouse_material_issue_allocation").update();
        db.sql("DELETE FROM warehouse_count_adjustment").update();
        db.sql("DELETE FROM warehouse_stock_movement").update();
        var session = api(POST, "/auth/login", null, Map.of("username", "keeper", "password", "integration-password"), 200);
        keeper = session.path("accessToken").asText();
        keeperId = session.path("userId").asText();
    }

    @Test
    void confirmsTwoOpeningBatchesAndKeepsTheOriginalSourceAndOperator() {
        String bin = location();
        String code = "OPEN-" + UUID.randomUUID();
        var draft = opening(bin, code);
        String path = OPENINGS + "/" + draft.at("/opening/openingId").asText();
        assertThat(draft.at("/opening/status").asText()).isEqualTo("DRAFT");
        assertThat(draft.at("/opening/batchId").isNull()).isTrue();
        assertThat(api(GET, "/warehouse/stocks/details?materialCode=" + code, keeper, null, 200).path("total").asInt()).isZero();
        assertThat(api(GET, "/warehouse/material-specs?keyword=" + code, keeper, null, 200).path("total").asInt()).isZero();

        var action = action(1);
        var first = api(POST, path + "/confirm", keeper, action, 200);
        assertThat(first.at("/opening/status").asText()).isEqualTo("CONFIRMED");
        assertThat(first.at("/opening/confirmedByName").asText()).isEqualTo("keeper");
        assertThat(first.at("/opening/confirmedAt").asText()).isNotBlank();
        assertThat(first.at("/movements/0/sourceType").asText()).isEqualTo("OPENING_STOCK");
        assertThat(api(POST, path + "/confirm", keeper, action, 200)).isEqualTo(first);

        String specId = api(GET, "/warehouse/material-specs?keyword=" + code, keeper, null, 200).at("/items/0/specificationId").asText();
        var secondDraft = api(POST, OPENINGS, keeper, Map.of("specificationId", specId, "locationId", bin, "quantity", "2",
                "sourceNote", "旧台账第二批", "requestId", UUID.randomUUID()), 201);
        var second = api(POST, OPENINGS + "/" + secondDraft.at("/opening/openingId").asText() + "/confirm", keeper, action(1), 200);
        assertThat(second.at("/opening/batchId")).isNotEqualTo(first.at("/opening/batchId"));
        var stock = api(GET, "/warehouse/stocks/details?materialCode=" + code, keeper, null, 200);
        assertThat(stock.path("items").findValuesAsText("sourceNote")).containsExactlyInAnyOrder("上线前台账", "旧台账第二批");
        var summary = api(GET, "/warehouse/stocks/summary?materialCode=" + code, keeper, null, 200);
        assertThat(summary.at("/items/0/onHandQuantity").asText()).isEqualTo("5.000");
        assertThat(summary.at("/items/0/openingQuantity").asText()).isEqualTo("5.000");
        assertThat(api(GET, path, keeper, null, 200)).isEqualTo(first);
    }

    @Test
    void frozenBinBlocksConfirmingButAnUnrelatedBinCanPostOpeningStock() {
        String bin = location();
        var count = api(POST, "/warehouse/counts", keeper, Map.of("locationId", bin, "requestId", UUID.randomUUID()), 201);
        String path = openingPath(opening(bin, "FROZEN-" + UUID.randomUUID()));
        api(POST, path + "/confirm", login("buyer"), action(1), 403);
        var attempt = action(1);
        var frozen = api(POST, path + "/confirm", keeper, attempt, 409);
        assertThat(frozen.path("code").asText()).isEqualTo("LOCATION_FROZEN");
        assertThat(frozen.path("locationId").asText()).isEqualTo(bin);
        assertThat(api(GET, path, keeper, null, 200).path("movements").size()).isZero();

        var other = opening(location(), "OTHER-" + UUID.randomUUID());
        api(POST, openingPath(other) + "/confirm", keeper, action(1), 200);
        api(POST, "/warehouse/counts/" + count.at("/count/countId").asText() + "/cancel", keeper,
                Map.of("version", 1, "reason", "完成冻结验收", "requestId", UUID.randomUUID()), 200);
        api(POST, path + "/confirm", keeper, attempt, 200);
    }

    @Test
    void openingPeriodClosesOnlyOnceTheCountAdjustmentIsPosted() {
        String bin = location();
        String openingPath = openingPath(opening(bin, "BEFORE-COUNT-" + UUID.randomUUID()));
        String countId = api(POST, "/warehouse/counts", keeper, Map.of("locationId", bin, "requestId", UUID.randomUUID()), 201)
                .at("/count/countId").asText();
        String count = "/warehouse/counts/" + countId;
        api(PUT, count, keeper, Map.of("version", 1, "requestId", UUID.randomUUID(), "extraLines",
                List.of(Map.of("specification", Map.of("materialCode", "GAIN-" + UUID.randomUUID(), "materialName", "盘盈钢卷", "unit", "T"),
                        "actualQuantity", "1.25", "reason", "核对账外实物"))), 200);
        api(POST, count + "/submit", keeper, action(2), 200);
        assertThat(api(GET, OPENINGS, keeper, null, 200).path("acceptingOpeningStock").asBoolean()).isTrue();
        api(POST, count + "/review", login("count-reviewer"),
                Map.of("version", 3, "requestId", UUID.randomUUID(), "decision", "APPROVE"), 200);
        assertClosed(openingPath, bin);
    }

    @Test
    void firstTransferCompetesWithAnOpeningConfirmationUnderTheWarehouseLock() throws Exception {
        String from = location();
        String to = location();
        var existing = openingPath(opening(from, "TRANSFER-BASE-" + UUID.randomUUID()));
        var originalAction = action(1);
        var posted = api(POST, existing + "/confirm", keeper, originalAction, 200);
        String racePath = openingPath(opening(to, "TRANSFER-RACE-" + UUID.randomUUID()));
        String unused = openingPath(opening(to, "TRANSFER-WAIT-" + UUID.randomUUID()));
        raceWithFirstDayPosting(racePath, "/warehouse/transfers", Map.of("batchId", posted.at("/opening/batchId").asText(),
                "fromLocationId", from, "toLocationId", to, "quantity", "1", "requestId", UUID.randomUUID()), 201);
        assertClosed(unused, to);
        assertThat(api(POST, existing + "/confirm", keeper, originalAction, 200)).isEqualTo(posted);
        var source = api(GET, "/warehouse/stock-movements?batchId=" + posted.at("/opening/batchId").asText()
                + "&sourceType=TRANSFER", keeper, null, 200);
        assertThat(source.path("items").findValuesAsText("sourceNote")).containsExactly("上线前台账", "上线前台账");
    }

    @Test
    void firstPurchaseInboundCompetesWithAnOpeningConfirmationUnderTheWarehouseLock() throws Exception {
        String bin = location();
        String receipt = pendingInboundConfirmation(bin);
        String racePath = openingPath(opening(bin, "INBOUND-RACE-" + UUID.randomUUID()));
        String unused = openingPath(opening(bin, "INBOUND-WAIT-" + UUID.randomUUID()));
        raceWithFirstDayPosting(racePath, receipt, action(1), 200);
        assertClosed(unused, bin);
    }

    @Test
    void openingConfirmationAlreadyWaitingForTheLockRechecksTheNewDailyPosting() throws Exception {
        String from = location();
        String to = location();
        String base = openingPath(opening(from, "FIRST-" + UUID.randomUUID()));
        var posted = api(POST, base + "/confirm", keeper, action(1), 200);
        String pending = openingPath(opening(to, "WAITING-" + UUID.randomUUID()));
        var transfer = Map.of("batchId", posted.at("/opening/batchId").asText(), "fromLocationId", from, "toLocationId", to,
                "quantity", "1", "requestId", UUID.randomUUID());
        var tx = new TransactionTemplate(transactionManager);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        var pool = Executors.newSingleThreadExecutor();
        try {
            var waiting = tx.execute(status -> {
                ledger.lock();
                var confirmation = pool.submit(() -> exchange(POST, pending + "/confirm", keeper, action(1)));
                awaitOpeningLockWait();
                transfers.create(keeperId, json.valueToTree(transfer));
                return confirmation;
            });
            var blocked = waiting.get(10, TimeUnit.SECONDS);
            assertThat(blocked.getStatusCode().value()).isEqualTo(409);
            assertThat(blocked.getBody().path("code").asText()).isEqualTo("OPENING_STOCK_CLOSED");
            assertThat(api(GET, pending, keeper, null, 200).path("movements").size()).isZero();
        } finally {
            pool.shutdownNow();
        }
    }

    private void awaitOpeningLockWait() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (db.sql("""
                    SELECT EXISTS(SELECT 1 FROM information_schema.PROCESSLIST
                        WHERE DB = DATABASE() AND ID <> CONNECTION_ID() AND INFO LIKE 'SELECT id FROM warehouse%FOR UPDATE')
                    """).query(Boolean.class).single()) return;
            try {
                Thread.sleep(10);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted while waiting for opening confirmation", error);
            }
        }
        throw new AssertionError("Opening confirmation did not reach the held warehouse lock");
    }

    @Test
    void warehouseIssuePostsActualAllocationsAndClosesOpeningStock() {
        String firstBin = location();
        String secondBin = location();
        String code = "ISSUE-" + UUID.randomUUID();
        var first = issueStock(firstBin, code, "5");
        var second = issueStock(secondBin, code, "5");
        var unrelated = issueStock(secondBin, code + "-OTHER", "5");
        var press = login("press1");
        var draft = openingPath(opening(secondBin, code + "-DRAFT"));
        var multi = api(POST, "/warehouse/material-requests", press, Map.of("department", "冲压车间", "purpose", "多明细整单验收",
                "requestId", UUID.randomUUID(), "lines", List.of(
                        Map.of("specificationId", first.at("/opening/batchId").asText(), "quantity", "3"),
                        Map.of("specificationId", unrelated.at("/opening/batchId").asText(), "quantity", "1"))), 201);
        var multiPath = "/warehouse/material-requests/" + multi.at("/request/materialRequestId").asText();
        var multiIssue = Map.of("version", 1, "requestId", UUID.randomUUID(), "allocations", List.of(
                allocate(multi.at("/lines/0/requestLineId").asText(), first, firstBin, "3"),
                allocate(multi.at("/lines/1/requestLineId").asText(), unrelated, firstBin, "1")));
        assertThat(api(POST, multiPath + "/issues", keeper, multiIssue, 409).path("code").asText()).isEqualTo("ISSUE_INSUFFICIENT_STOCK");
        var unchanged = api(GET, multiPath, press, null, 200);
        assertThat(unchanged.path("issues").size()).isZero();
        assertThat(unchanged.path("lines").findValuesAsText("issuedQuantity")).containsExactly("0.000", "0.000");
        String request = requestMaterial(press, first, "10");
        var detail = api(GET, request, press, null, 200);
        String line = detail.at("/lines/0/requestLineId").asText();
        String candidates = request + "/issue-stock?requestLineId=" + line;
        assertThat(api(GET, candidates, keeper, null, 200).path("items").findValuesAsText("batchId"))
                .containsExactly(first.at("/opening/batchId").asText(), second.at("/opening/batchId").asText());
        var later = api(GET, candidates + "&page=2&size=1", keeper, null, 200);
        assertThat(later.path("total").asInt()).isEqualTo(2);
        assertThat(later.path("items").findValuesAsText("batchId")).containsExactly(second.at("/opening/batchId").asText());
        var wrong = Map.of("version", 1, "requestId", UUID.randomUUID(), "allocations",
                List.of(allocate(line, first, firstBin, "3"), allocate(line, unrelated, secondBin, "1")));
        assertThat(api(POST, request + "/issues", keeper, wrong, 409).path("code").asText()).isEqualTo("ISSUE_SPECIFICATION_MISMATCH");
        var shortage = Map.of("version", 1, "requestId", UUID.randomUUID(), "allocations",
                List.of(allocate(line, first, firstBin, "3"), allocate(line, second, secondBin, "6")));
        assertThat(api(POST, request + "/issues", keeper, shortage, 409).path("code").asText()).isEqualTo("ISSUE_INSUFFICIENT_STOCK");
        var body = Map.of("version", 1, "requestId", UUID.randomUUID(), "allocations",
                List.of(allocate(line, first, firstBin, "3"), allocate(line, second, secondBin, "5")));
        var count = api(POST, "/warehouse/counts", keeper, Map.of("locationId", secondBin, "requestId", UUID.randomUUID()), 201);
        assertThat(api(POST, request + "/issues", keeper, body, 409).path("code").asText()).isEqualTo("LOCATION_FROZEN");
        assertThat(api(GET, candidates, keeper, null, 200).path("total").asInt()).isOne();
        assertThat(api(GET, request, press, null, 200).path("issues").size()).isZero();
        assertThat(api(GET, OPENINGS, keeper, null, 200).path("acceptingOpeningStock").asBoolean()).isTrue();
        api(POST, "/warehouse/counts/" + count.at("/count/countId").asText() + "/cancel", keeper,
                Map.of("version", 1, "requestId", UUID.randomUUID(), "reason", "完成冻结验收"), 200);
        api(POST, request + "/issues", press, body, 403);
        var posted = api(POST, request + "/issues", keeper, body, 201);
        assertThat(posted.at("/request/status").asText()).isEqualTo("PARTIALLY_ISSUED");
        assertThat(posted.at("/lines/0/issuedQuantity").asText()).isEqualTo("8.000");
        assertThat(posted.at("/lines/0/pendingQuantity").asText()).isEqualTo("2.000");
        assertThat(posted.at("/issues/0/allocations").size()).isEqualTo(2);
        assertThat(api(POST, request + "/issues", keeper, body, 201)).isEqualTo(posted);
        assertClosed(draft, secondBin);
        api(POST, request + "/cancel", press, Map.of("version", 2, "requestId", UUID.randomUUID(), "reason", "测试撤单"), 409);
        var completed = api(POST, request + "/issues", keeper, Map.of("version", 2, "requestId", UUID.randomUUID(),
                "allocations", List.of(allocate(line, first, firstBin, "2"))), 201);
        assertThat(completed.at("/request/status").asText()).isEqualTo("COMPLETED");
        var movements = api(GET, "/warehouse/stock-movements?sourceType=MATERIAL_ISSUE&materialCode=" + code, keeper, null, 200);
        assertThat(movements.path("total").asInt()).isEqualTo(3);
    }

    @Test
    void warehouseIssueConcurrentOrdersCannotBothSpendTheSameTenTonnes() throws Exception {
        String bin = location();
        String code = "COMPETE-" + UUID.randomUUID();
        var opening = issueStock(bin, code, "10");
        var press = login("press1");
        var machining = login("machining1");
        var paths = List.of(requestMaterial(press, opening, "7"), requestMaterial(machining, opening, "7", "机加工车间"));
        var ids = paths.stream().map(path -> api(GET, path, keeper, null, 200).at("/lines/0/requestLineId").asText()).toList();
        var gate = new CyclicBarrier(2);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var first = workers.submit(() -> {
                gate.await(10, TimeUnit.SECONDS);
                return exchange(POST, paths.get(0) + "/issues", keeper, issueCommand(ids.get(0), opening, bin, "7"));
            });
            var second = workers.submit(() -> {
                gate.await(10, TimeUnit.SECONDS);
                return exchange(POST, paths.get(1) + "/issues", keeper, issueCommand(ids.get(1), opening, bin, "7"));
            });
            var results = List.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS));
            assertThat(results.stream().map(result -> result.getStatusCode().value())).containsExactlyInAnyOrder(201, 409);
            int loser = results.get(0).getStatusCode().value() == 409 ? 0 : 1;
            assertThat(results.get(loser).getBody().path("remainingQuantity").asText()).isEqualTo("3.000");
            var retry = api(POST, paths.get(loser) + "/issues", keeper, issueCommand(ids.get(loser), opening, bin, "3"), 201);
            assertThat(retry.at("/lines/0/pendingQuantity").asText()).isEqualTo("4.000");
            var stock = api(GET, "/warehouse/stocks/summary?materialCode=" + code, keeper, null, 200);
            assertThat(stock.at("/items/0/availableQuantity").asText()).isEqualTo("0.000");
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void warehouseStopRemainderApprovesTwoTonnesWithoutPostingStock() {
        var flow = partiallyIssued();
        var peer = login("press2");
        var stop = stopRequest(2, "生产计划减量");
        var pending = api(POST, flow.path() + "/stop", peer, stop, 200);
        assertThat(pending.at("/request/status").asText()).isEqualTo("STOP_PENDING");
        assertThat(pending.at("/lines/0/pendingQuantity").asText()).isEqualTo("2.000");
        assertThat(pending.at("/history/2/actorName").asText()).isEqualTo("press2");
        assertThat(api(POST, flow.path() + "/stop", peer, stop, 200)).isEqualTo(pending);
        assertThat(api(GET, "/warehouse/material-requests?status=STOP_PENDING&keyword=" + pending.at("/request/number").asText(),
                keeper, null, 200).path("total").asInt()).isOne();
        assertThat(api(POST, flow.path() + "/issues", keeper, remainingIssue(flow, 3), 409).path("code").asText())
                .isEqualTo("REQUEST_STOP_PENDING");
        var review = stopReview(3, "APPROVE", "确认车间无需余料");
        api(POST, flow.path() + "/stop/review", peer, review, 403);
        var closed = api(POST, flow.path() + "/stop/review", keeper, review, 200);
        assertThat(closed.at("/request/status").asText()).isEqualTo("REMAINDER_CLOSED");
        assertThat(closed.at("/lines/0/issuedQuantity").asText()).isEqualTo("8.000");
        assertThat(closed.at("/lines/0/closedQuantity").asText()).isEqualTo("2.000");
        assertThat(closed.at("/lines/0/pendingQuantity").asText()).isEqualTo("0.000");
        assertThat(closed.at("/history/3/reason").asText()).isEqualTo("确认车间无需余料");
        assertThat(closed.at("/history/3/action").asText()).isEqualTo("STOP_APPROVED");
        assertThat(closed.at("/issues/0")).isEqualTo(pending.at("/issues/0"));
        assertThat(api(POST, flow.path() + "/stop/review", keeper, review, 200)).isEqualTo(closed);
        assertThat(api(GET, flow.path(), peer, null, 200)).isEqualTo(closed);
        api(POST, flow.path() + "/stop", peer, stopRequest(4, "重复要求"), 409);
        assertThat(api(GET, "/warehouse/stocks/summary?materialCode=" + flow.code(), keeper, null, 200)
                .at("/items/0/availableQuantity").asText()).isEqualTo("2.000");
    }

    @Test
    void warehouseStopRemainderRejectionRequiresAReasonAndRestoresIssuance() {
        var flow = partiallyIssued();
        var offDepartment = login("machining1");
        var neverIssued = requestMaterial(flow.requester(), flow.opening(), "1");
        api(POST, neverIssued + "/stop", flow.requester(), stopRequest(1, "尚未发料"), 409);
        api(POST, flow.path() + "/stop", keeper, stopRequest(2, "替车间申请"), 403);
        api(POST, flow.path() + "/stop", offDepartment, stopRequest(2, "跨车间申请"), 404);
        api(POST, flow.path() + "/stop", flow.requester(), action(2), 400);
        api(POST, flow.path() + "/stop", flow.requester(), stopRequest(2, "暂不用料"), 200);
        api(POST, flow.path() + "/stop", flow.requester(), stopRequest(3, "已有待处理申请"), 409);
        api(POST, flow.path() + "/stop/review", keeper, stopReview(3, "REJECT", "   "), 400);
        assertThat(api(GET, flow.path(), keeper, null, 200).at("/request/status").asText()).isEqualTo("STOP_PENDING");
        var rejected = api(POST, flow.path() + "/stop/review", keeper, stopReview(3, "REJECT", "生产仍需补料"), 200);
        assertThat(rejected.at("/request/status").asText()).isEqualTo("PARTIALLY_ISSUED");
        assertThat(rejected.at("/lines/0/pendingQuantity").asText()).isEqualTo("2.000");
        assertThat(rejected.at("/lines/0/closedQuantity").asText()).isEqualTo("0.000");
        assertThat(rejected.at("/history/3/action").asText()).isEqualTo("STOP_REJECTED");
        assertThat(rejected.at("/history/3/reason").asText()).isEqualTo("生产仍需补料");
        var completed = api(POST, flow.path() + "/issues", keeper, remainingIssue(flow, 4), 201);
        assertThat(completed.at("/request/status").asText()).isEqualTo("COMPLETED");
        assertThat(completed.at("/lines/0/issuedQuantity").asText()).isEqualTo("10.000");
        api(POST, flow.path() + "/stop", flow.requester(), stopRequest(5, "已经发完"), 409);
    }

    @Test
    void warehouseStopRemainderAndIssuanceSerializeForTheSameRequest() throws Exception {
        var flow = partiallyIssued();
        var start = new CyclicBarrier(2);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var stop = workers.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return exchange(POST, flow.path() + "/stop", flow.requester(), stopRequest(2, "车间调整"));
            });
            var issue = workers.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return exchange(POST, flow.path() + "/issues", keeper, remainingIssue(flow, 2));
            });
            var stopResult = stop.get(15, TimeUnit.SECONDS);
            var issueResult = issue.get(15, TimeUnit.SECONDS);
            int stopStatus = stopResult.getStatusCode().value();
            int issueStatus = issueResult.getStatusCode().value();
            var current = api(GET, flow.path(), flow.requester(), null, 200);
            if (stopStatus == 200) {
                assertThat(issueStatus).isEqualTo(409);
                assertThat(issueResult.getBody().path("status").asText()).isEqualTo("STOP_PENDING");
                assertThat(issueResult.getBody().at("/pendingLines/0/pendingQuantity").asText()).isEqualTo("2.000");
                assertThat(current.at("/request/status").asText()).isEqualTo("STOP_PENDING");
                assertThat(current.at("/lines/0/issuedQuantity").asText()).isEqualTo("8.000");
                assertThat(current.at("/lines/0/pendingQuantity").asText()).isEqualTo("2.000");
                assertThat(current.path("issues").size()).isOne();
            } else {
                assertThat(stopStatus).isEqualTo(409);
                assertThat(issueStatus).isEqualTo(201);
                assertThat(stopResult.getBody().path("status").asText()).isEqualTo("COMPLETED");
                assertThat(stopResult.getBody().at("/pendingLines/0/pendingQuantity").asText()).isEqualTo("0.000");
                assertThat(current.at("/request/status").asText()).isEqualTo("COMPLETED");
                assertThat(current.at("/lines/0/issuedQuantity").asText()).isEqualTo("10.000");
                assertThat(current.at("/lines/0/pendingQuantity").asText()).isEqualTo("0.000");
                assertThat(current.path("issues").size()).isEqualTo(2);
            }
            assertThat(current.at("/lines/0/closedQuantity").asText()).isEqualTo("0.000");
            assertThat(current.at("/request/version").asInt()).isEqualTo(3);
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void warehouseReturnCreditsTheOriginalAllocationWithoutReopeningTheRequest() {
        var flow = partiallyIssued();
        var completed = api(POST, flow.path() + "/issues", keeper, remainingIssue(flow, 2), 201);
        var originalIssue = completed.at("/issues/0");
        var originalAllocation = originalIssue.at("/allocations/0");
        String issueId = originalIssue.path("issueId").asText();
        String path = "/warehouse/issues/" + issueId + "/returns";
        var command = returnCommand(3, originalAllocation.path("allocationId").asText(), "2");
        api(POST, path, flow.requester(), command, 403);
        api(POST, path, keeper, returnCommand(3, completed.at("/issues/1/allocations/0/allocationId").asText(), "1"), 400);
        var returned = api(POST, path, keeper, command, 201);
        assertThat(returned.at("/request/status").asText()).isEqualTo("COMPLETED");
        assertThat(returned.at("/lines/0/issuedQuantity").asText()).isEqualTo("10.000");
        assertThat(returned.at("/lines/0/returnedQuantity").asText()).isEqualTo("2.000");
        assertThat(returned.at("/lines/0/netIssuedQuantity").asText()).isEqualTo("8.000");
        assertThat(returned.at("/lines/0/pendingQuantity").asText()).isEqualTo("0.000");
        assertThat(returned.at("/issues/0/allocations/0/returnedQuantity").asText()).isEqualTo("2.000");
        assertThat(returned.at("/issues/0/allocations/0/returnableQuantity").asText()).isEqualTo("6.000");
        var returnRecord = returned.at("/issues/0/returns/0");
        var line = returnRecord.at("/lines/0");
        assertThat(line.path("issueAllocationId")).isEqualTo(originalAllocation.path("allocationId"));
        assertThat(line.path("originalMovementId")).isEqualTo(originalAllocation.path("movementId"));
        assertThat(line.path("batchId")).isEqualTo(originalAllocation.path("batchId"));
        assertThat(line.path("locationId")).isEqualTo(originalAllocation.path("locationId"));
        assertThat(line.path("quantity").asText()).isEqualTo("2.000");
        assertThat(api(POST, path, keeper, command, 201)).isEqualTo(returned);
        var changed = new java.util.HashMap<>(command);
        changed.put("reason", "复用请求号时更改原因");
        assertThat(api(POST, path, keeper, changed, 409).path("code").asText()).isEqualTo("REQUEST_ID_CONFLICT");
        var ledger = api(GET, "/warehouse/stock-movements?sourceType=MATERIAL_RETURN&sourceId=" + returnRecord.path("returnId").asText(), keeper, null, 200);
        assertThat(ledger.path("total").asInt()).isOne();
        assertThat(ledger.at("/items/0/movementId")).isEqualTo(line.path("movementId"));
        assertThat(ledger.at("/items/0/sourceNote").asText()).isEqualTo("发料验收期初");
        assertThat(ledger.at("/items/0/balanceAfter").asText()).isEqualTo("2.000");
        String returnSource = "/warehouse/material-requests/return/" + returnRecord.path("returnId").asText();
        assertThat(api(GET, returnSource, keeper, null, 200)).isEqualTo(returned);
        api(GET, returnSource, flow.requester(), null, 403);
        assertThat(api(GET, flow.path(), flow.requester(), null, 200)).isEqualTo(returned);
    }

    @Test
    void warehouseReturnsRespectFrozenBinsAndCumulativeAllocationLimits() {
        var flow = partiallyIssued();
        var initial = api(GET, flow.path(), flow.requester(), null, 200);
        String allocation = initial.at("/issues/0/allocations/0/allocationId").asText();
        String path = "/warehouse/issues/" + initial.at("/issues/0/issueId").asText() + "/returns";
        api(POST, path, keeper, returnCommand(2, allocation, "2"), 201);
        var count = api(POST, "/warehouse/counts", keeper, Map.of("locationId", flow.bin(), "requestId", UUID.randomUUID()), 201);
        var second = returnCommand(3, allocation, "1");
        assertThat(api(POST, path, keeper, second, 409).path("code").asText()).isEqualTo("LOCATION_FROZEN");
        api(POST, "/warehouse/counts/" + count.at("/count/countId").asText() + "/cancel", keeper,
                Map.of("version", 1, "reason", "验收解冻", "requestId", UUID.randomUUID()), 200);
        var returned = api(POST, path, keeper, second, 201);
        assertThat(returned.at("/request/status").asText()).isEqualTo("PARTIALLY_ISSUED");
        assertThat(returned.at("/lines/0/pendingQuantity").asText()).isEqualTo("2.000");
        assertThat(returned.at("/lines/0/returnedQuantity").asText()).isEqualTo("3.000");
        var excess = api(POST, path, keeper, returnCommand(4, allocation, "6"), 409);
        assertThat(excess.path("code").asText()).isEqualTo("RETURN_EXCEEDS_ISSUED");
        assertThat(excess.path("remainingQuantity").asText()).isEqualTo("5.000");
        var duplicate = Map.of("version", 4, "requestId", UUID.randomUUID(), "reason", "同一分配需要合为一行",
                "lines", List.of(Map.of("issueAllocationId", allocation, "quantity", "3"),
                        Map.of("issueAllocationId", allocation, "quantity", "3")));
        api(POST, path, keeper, duplicate, 400);
        var invalid = Map.of("version", 4, "requestId", UUID.randomUUID(), "reason", "第二行分配不存在",
                "lines", List.of(Map.of("issueAllocationId", allocation, "quantity", "1"),
                        Map.of("issueAllocationId", UUID.randomUUID(), "quantity", "1")));
        api(POST, path, keeper, invalid, 400);
        assertThat(api(GET, flow.path(), flow.requester(), null, 200)).isEqualTo(returned);
        assertThat(api(GET, "/warehouse/stocks/details?materialCode=" + flow.code() + "&locationId=" + flow.bin(), keeper, null, 200)
                .at("/items/0/onHandQuantity").asText()).isEqualTo("5.000");
    }

    @Test
    void warehouseReturnSerializesReturnsFromTwoAccounts() throws Exception {
        var flow = partiallyIssued();
        var original = api(GET, flow.path(), flow.requester(), null, 200);
        String allocation = original.at("/issues/0/allocations/0/allocationId").asText();
        String path = "/warehouse/issues/" + original.at("/issues/0/issueId").asText() + "/returns";
        String admin = login("admin");
        var gate = new CyclicBarrier(2);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var first = workers.submit(() -> {
                gate.await(10, TimeUnit.SECONDS);
                return exchange(POST, path, keeper, returnCommand(2, allocation, "5"));
            });
            var second = workers.submit(() -> {
                gate.await(10, TimeUnit.SECONDS);
                return exchange(POST, path, admin, returnCommand(2, allocation, "5"));
            });
            assertThat(List.of(first.get(15, TimeUnit.SECONDS).getStatusCode().value(),
                    second.get(15, TimeUnit.SECONDS).getStatusCode().value())).containsExactlyInAnyOrder(201, 409);
            assertThat(api(POST, path, admin, returnCommand(3, allocation, "5"), 409).path("remainingQuantity").asText()).isEqualTo("3.000");
            var last = api(POST, path, admin, returnCommand(3, allocation, "3"), 201);
            assertThat(last.at("/lines/0/returnedQuantity").asText()).isEqualTo("8.000");
            assertThat(last.at("/lines/0/netIssuedQuantity").asText()).isEqualTo("0.000");
            assertThat(last.at("/lines/0/pendingQuantity").asText()).isEqualTo("2.000");
            assertThat(last.at("/issues/0/returns").size()).isEqualTo(2);
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void warehouseCorrectsAnIssueThroughIndependentReviewAndReissuesActualQuantity() {
        var flow = partiallyIssued();
        var completed = api(POST, flow.path() + "/issues", keeper, remainingIssue(flow, 2), 201);
        var issue = completed.at("/issues/0");
        var path = "/warehouse/issues/" + issue.path("issueId").asText() + "/corrections";
        var request = api(POST, path, keeper, stopRequest(3, "首笔发料误记八吨，实际只发六吨"), 201);
        var correction = request.at("/issues/0/corrections/0");
        assertThat(correction.path("status").asText()).isEqualTo("PENDING");
        assertThat(request.at("/lines/0/issuedQuantity").asText()).isEqualTo("10.000");
        var review = path + "/" + correction.path("correctionId").asText() + "/review";
        var approve = stopReview(4, "APPROVE", "复核完毕，同意按实重发");
        api(POST, review, keeper, approve, 403);
        var reviewer = login("issue-reviewer");
        assertThat(api(GET, "/warehouse/material-requests?pendingCorrection=true", reviewer, null, 200)
                .path("items").findValuesAsText("materialRequestId")).contains(request.at("/request/materialRequestId").asText());
        var reviewerDetail = api(GET, flow.path(), reviewer, null, 200);
        assertThat(reviewerDetail.path("issues").findValuesAsText("issueId")).containsExactly(issue.path("issueId").asText());
        assertThat(reviewerDetail.at("/issues/0/allocations/0/balanceAfter").asText()).isEqualTo("2.000");
        api(POST, path, reviewer, stopRequest(4, "审核角色不能提交"), 403);
        var approved = api(POST, review, reviewer, approve, 200);
        assertThat(approved.at("/issues/0/corrections/0/status").asText()).isEqualTo("APPROVED");
        assertThat(approved.at("/issues/0/reversed").asBoolean()).isTrue();
        assertThat(approved.at("/issues/0/allocations/0/quantity").asText()).isEqualTo("8.000");
        assertThat(approved.at("/issues/0/allocations/0/returnableQuantity").asText()).isEqualTo("0.000");
        assertThat(approved.at("/lines/0/issuedQuantity").asText()).isEqualTo("2.000");
        assertThat(approved.at("/lines/0/pendingQuantity").asText()).isEqualTo("8.000");
        assertThat(approved.at("/issues/0/corrections/0/movements/0/batchId")).isEqualTo(issue.at("/allocations/0/batchId"));
        assertThat(approved.at("/issues/0/corrections/0/movements/0/locationId").asText()).isEqualTo(flow.bin());
        api(POST, "/warehouse/issues/" + issue.path("issueId").asText() + "/returns", keeper,
                returnCommand(5, issue.at("/allocations/0/allocationId").asText(), "1"), 409);
        var reposted = api(POST, flow.path() + "/issues", keeper, Map.of("version", 5, "requestId", UUID.randomUUID(),
                "allocations", List.of(allocate(flow.line(), flow.opening(), flow.bin(), "6"))), 201);
        assertThat(reposted.at("/lines/0/issuedQuantity").asText()).isEqualTo("8.000");
        assertThat(reposted.at("/lines/0/pendingQuantity").asText()).isEqualTo("2.000");
        assertThat(reposted.at("/lines/0/returnedQuantity").asText()).isEqualTo("0.000");
        assertThat(api(POST, review, reviewer, approve, 200)).isEqualTo(approved);
        String correctionId = correction.path("correctionId").asText();
        assertThat(api(GET, "/warehouse/material-requests/correction/" + correctionId, keeper, null, 200)).isEqualTo(reposted);
        var history = api(GET, "/warehouse/stock-movements?sourceType=MATERIAL_ISSUE_REVERSAL&sourceId=" + correctionId, keeper, null, 200);
        assertThat(history.path("total").asInt()).isOne();
        assertThat(history.at("/items/0/quantity").asText()).isEqualTo("8.000");
        assertThat(api(GET, "/warehouse/stocks/details?materialCode=" + flow.code() + "&locationId=" + flow.bin(), keeper, null, 200)
                .at("/items/0/onHandQuantity").asText()).isEqualTo("2.000");
    }

    @Test
    void warehouseCorrectionRollsBackAllOriginalBinsAndAllowsRejection() {
        var first = location();
        var second = location();
        String code = "ISSUE-CORRECTION-" + UUID.randomUUID();
        var fromFirst = issueStock(first, code, "6");
        var fromSecond = issueStock(second, code, "4");
        var requester = login("press1");
        var reviewer = login("issue-reviewer");
        var admin = login("admin");
        String order = requestMaterial(requester, fromFirst, "10");
        String line = api(GET, order, requester, null, 200).at("/lines/0/requestLineId").asText();
        api(GET, order, reviewer, null, 404);
        var issued = api(POST, order + "/issues", keeper, Map.of("version", 1, "requestId", UUID.randomUUID(), "allocations", List.of(
                allocate(line, fromFirst, first, "6"), allocate(line, fromSecond, second, "4"))), 201);
        String path = "/warehouse/issues/" + issued.at("/issues/0/issueId").asText() + "/corrections";
        var pending = api(POST, path, admin, stopRequest(2, "两行均需核对"), 201);
        String correction = pending.at("/issues/0/corrections/0/correctionId").asText();
        String review = path + "/" + correction + "/review";
        var self = api(POST, review, admin, stopReview(3, "APPROVE", "同一账号"), 403);
        assertThat(self.path("code").asText()).isEqualTo("ISSUE_CORRECTION_SELF_REVIEW");
        api(POST, "/warehouse/counts", keeper, Map.of("locationId", second, "requestId", UUID.randomUUID()), 201);
        var frozen = api(POST, review, reviewer, stopReview(3, "APPROVE", "确认更正"), 409);
        assertThat(frozen.path("code").asText()).isEqualTo("LOCATION_FROZEN");
        assertThat(frozen.path("locationId").asText()).isEqualTo(second);
        assertThat(api(GET, order, requester, null, 200)).isEqualTo(pending);
        assertThat(api(GET, "/warehouse/stock-movements?sourceId=" + correction, keeper, null, 200).path("total").asInt()).isZero();
        var rejected = api(POST, review, reviewer, stopReview(3, "REJECT", "库位盘点后再核对"), 200);
        assertThat(rejected.at("/issues/0/corrections/0/reviewReason").asText()).isEqualTo("库位盘点后再核对");
        assertThat(rejected.at("/lines/0/issuedQuantity").asText()).isEqualTo("10.000");
        assertThat(rejected.at("/request/status").asText()).isEqualTo("COMPLETED");
        assertThat(api(POST, path, keeper, stopRequest(4, "补齐凭证后重新申请"), 201).at("/issues/0/corrections").size()).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void warehouseCorrectionCompetesWithActualReturnOrRemainderClosure(boolean closing) throws Exception {
        var reviewer = login("issue-reviewer");
        var flow = partiallyIssued();
        var initial = api(GET, flow.path(), keeper, null, 200);
        String original = "/warehouse/issues/" + initial.at("/issues/0/issueId").asText();
        String path = original + "/corrections";
        var pending = api(POST, path, keeper, stopRequest(2, "发料记录需更正"), 201);
        String review = path + "/" + pending.at("/issues/0/corrections/0/correctionId").asText() + "/review";
        if (closing) api(POST, flow.path() + "/stop", flow.requester(), stopRequest(3, "剩余停止"), 200);
        int version = closing ? 4 : 3;
        String competing = closing ? flow.path() + "/stop/review" : original + "/returns";
        var otherInput = closing ? stopReview(version, "APPROVE", "结清") :
                returnCommand(version, initial.at("/issues/0/allocations/0/allocationId").asText(), "1");
        var gate = new CyclicBarrier(2);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var approval = workers.submit(() -> {
                gate.await(10, TimeUnit.SECONDS);
                return exchange(POST, review, reviewer, stopReview(version, "APPROVE", "核对通过"));
            });
            var other = workers.submit(() -> {
                gate.await(10, TimeUnit.SECONDS);
                return exchange(POST, competing, keeper, otherInput);
            });
            int approved = approval.get(15, TimeUnit.SECONDS).getStatusCode().value();
            int competed = other.get(15, TimeUnit.SECONDS).getStatusCode().value();
            assertThat(List.of(approved, competed).stream().filter(code -> code == 409).count()).isEqualTo(1);
            var current = api(GET, flow.path(), keeper, null, 200);
            int latest = current.at("/request/version").asInt();
            if (approved == 200) {
                assertThat(competed).isEqualTo(409);
                assertThat(current.at("/lines/0/issuedQuantity").asText()).isEqualTo("0.000");
                if (closing) {
                    var resumed = api(POST, competing, keeper, stopReview(latest, "REJECT", "恢复发料"), 200);
                    assertThat(resumed.at("/request/status").asText()).isEqualTo("PENDING_ISSUE");
                } else {
                    assertThat(api(POST, competing, keeper, returnCommand(latest, initial.at("/issues/0/allocations/0/allocationId").asText(), "1"), 409)
                            .path("code").asText()).isEqualTo("MATERIAL_ISSUE_REVERSED");
                }
            } else {
                assertThat(competed).isEqualTo(closing ? 200 : 201);
                assertThat(api(POST, review, reviewer, stopReview(latest, "APPROVE", "重新核对"), 409)
                        .path("code").asText()).isEqualTo(closing ? "ISSUE_REQUEST_REMAINDER_CLOSED" : "ISSUE_ALREADY_RETURNED");
                assertThat(current.at("/lines/0/issuedQuantity").asText()).isEqualTo("8.000");
            }
        } finally {
            workers.shutdownNow();
        }
    }

    private Map<String, Object> returnCommand(int version, String allocationId, String quantity) {
        return Map.of("version", version, "requestId", UUID.randomUUID(), "reason", "现场实物已退回",
                "lines", List.of(Map.of("issueAllocationId", allocationId, "quantity", quantity)));
    }

    private record PartialIssue(String path, String line, JsonNode opening, String bin, String code, String requester) {}

    private PartialIssue partiallyIssued() {
        String bin = location();
        String code = "STOP-" + UUID.randomUUID();
        var opening = issueStock(bin, code, "10");
        var requester = login("press1");
        String path = requestMaterial(requester, opening, "10");
        String line = api(GET, path, requester, null, 200).at("/lines/0/requestLineId").asText();
        api(POST, path + "/issues", keeper, issueCommand(line, opening, bin, "8"), 201);
        return new PartialIssue(path, line, opening, bin, code, requester);
    }

    private Map<String, Object> stopReview(int version, String decision, String reason) {
        return Map.of("version", version, "requestId", UUID.randomUUID(), "decision", decision, "reason", reason);
    }

    private Map<String, Object> stopRequest(int version, String reason) {
        return Map.of("version", version, "requestId", UUID.randomUUID(), "reason", reason);
    }

    private Map<String, Object> remainingIssue(PartialIssue flow, int version) {
        return Map.of("version", version, "requestId", UUID.randomUUID(), "allocations",
                List.of(allocate(flow.line(), flow.opening(), flow.bin(), "2")));
    }

    private Map<String, Object> issueCommand(String line, JsonNode opening, String bin, String quantity) {
        return Map.of("version", 1, "requestId", UUID.randomUUID(), "allocations", List.of(allocate(line, opening, bin, quantity)));
    }

    private JsonNode issueStock(String bin, String code, String quantity) {
        var draft = api(POST, OPENINGS, keeper, Map.of("locationId", bin, "sourceNote", "发料验收期初",
                "specification", Map.of("materialCode", code, "materialName", "发料钢卷", "unit", "T"),
                "quantity", quantity, "requestId", UUID.randomUUID()), 201);
        return api(POST, openingPath(draft) + "/confirm", keeper, action(1), 200);
    }

    private String requestMaterial(String requester, JsonNode opening, String quantity) {
        return requestMaterial(requester, opening, quantity, "冲压车间");
    }

    private String requestMaterial(String requester, JsonNode opening, String quantity, String department) {
        var order = api(POST, "/warehouse/material-requests", requester, Map.of("department", department, "purpose", "发料验收",
                "requestId", UUID.randomUUID(), "lines", List.of(Map.of("specificationId", opening.at("/opening/batchId").asText(),
                        "quantity", quantity))), 201);
        return "/warehouse/material-requests/" + order.at("/request/materialRequestId").asText();
    }

    private Map<String, String> allocate(String line, JsonNode opening, String bin, String amount) {
        return Map.of("requestLineId", line, "batchId", opening.at("/opening/batchId").asText(), "locationId", bin, "quantity", amount);
    }

    private void assertClosed(String draft, String bin) {
        assertThat(api(GET, OPENINGS, keeper, null, 200).path("acceptingOpeningStock").asBoolean()).isFalse();
        var blocked = api(POST, draft + "/confirm", keeper, action(1), 409);
        assertThat(blocked.path("code").asText()).isEqualTo("OPENING_STOCK_CLOSED");
        assertThat(api(GET, draft, keeper, null, 200).at("/opening/status").asText()).isEqualTo("DRAFT");
        assertThat(api(GET, draft, keeper, null, 200).path("movements").size()).isZero();
        assertThat(api(POST, OPENINGS, keeper, openingInput(bin, "LATE-" + UUID.randomUUID()), 409).path("code").asText())
                .isEqualTo("OPENING_STOCK_CLOSED");
    }

    private void raceWithFirstDayPosting(String opening, String daily, Map<String, Object> dailyInput, int dailyStatus) throws Exception {
        var gate = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        var command = action(1);
        try {
            var first = pool.submit(() -> {
                gate.await(10, TimeUnit.SECONDS);
                return exchange(POST, opening + "/confirm", keeper, command);
            });
            var second = pool.submit(() -> {
                gate.await(10, TimeUnit.SECONDS);
                return exchange(POST, daily, keeper, dailyInput);
            });
            var result = first.get(15, TimeUnit.SECONDS);
            var dailyResult = second.get(15, TimeUnit.SECONDS);
            assertThat(dailyResult.getStatusCode().value()).isEqualTo(dailyStatus);
            if (result.getStatusCode().value() == 200) {
                var openedAt = Instant.parse(result.getBody().at("/movements/0/occurredAt").asText());
                var dailyAt = Instant.parse(dailyResult.getBody().at("/movements/0/occurredAt").asText());
                assertThat(openedAt).isBeforeOrEqualTo(dailyAt);
                assertThat(api(POST, opening + "/confirm", keeper, command, 200)).isEqualTo(result.getBody());
                assertThat(api(GET, opening, keeper, null, 200).path("movements").size()).isOne();
            } else {
                assertThat(result.getStatusCode().value()).isEqualTo(409);
                assertThat(result.getBody().path("code").asText()).isEqualTo("OPENING_STOCK_CLOSED");
                assertThat(api(GET, opening, keeper, null, 200).path("movements").size()).isZero();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private String pendingInboundConfirmation(String bin) {
        String buyer = login("buyer");
        String receiver = login("receiver");
        String code = "IN-" + UUID.randomUUID().toString().substring(0, 20);
        var supplier = api(POST, "/purchase/suppliers", buyer, Map.of("code", code, "name", "首批供应商", "type", "原料"), 201);
        var plan = api(POST, "/purchase/plans", buyer, Map.of("department", "冲压车间", "purpose", "首笔入库验收", "neededOn", "2090-01-20",
                "lines", List.of(Map.of("materialCode", code, "materialName", "首批冷轧卷", "unit", "T", "quantity", "4"))), 201);
        String planPath = "/purchase/plans/" + plan.path("planId").asText();
        api(POST, planPath + "/submit", buyer, action(1), 200);
        api(POST, planPath + "/review", login("reviewer"), Map.of("version", 2, "requestId", UUID.randomUUID(), "decision", "APPROVE"), 200);
        var allocations = List.of(Map.of("planLineId", plan.at("/lines/0/planLineId").asText(), "quantity", "4"));
        var contract = api(POST, "/purchase/contracts", buyer, Map.of("number", code, "supplierId", supplier.path("supplierId").asText(),
                "signedOn", "2090-01-18", "lines", List.of(Map.of("quantity", "4", "allocations", allocations))), 201);
        String contractPath = "/purchase/contracts/" + contract.path("contractId").asText();
        api(POST, contractPath + "/activate", buyer, action(1), 200);
        String lineId = contract.at("/lines/0/contractLineId").asText();
        var receipt = api(POST, contractPath + "/receipts", receiver, Map.of("deliveryNo", code, "arrivedAt", "2090-01-19T14:05:00+08:00",
                "lines", List.of(Map.of("contractLineId", lineId, "weighedQuantity", "4", "acceptedQuantity", "4", "returnedQuantity", "0",
                        "allocations", allocations))), 201);
        var formal = api(POST, "/purchase/receipts/" + receipt.path("receiptId").asText() + "/submit", receiver, action(1), 200);
        var inbound = api(POST, "/warehouse/inbounds", keeper, Map.of("receiptId", formal.path("receiptId").asText(),
                "sourceVersion", formal.path("version").asLong(), "requestId", UUID.randomUUID(),
                "lines", List.of(Map.of("contractLineId", lineId, "locationId", bin, "quantity", "4"))), 201);
        return "/warehouse/inbounds/" + inbound.at("/inbound/inboundId").asText() + "/confirm";
    }

    private static String openingPath(JsonNode draft) {
        return OPENINGS + "/" + draft.at("/opening/openingId").asText();
    }

    private JsonNode opening(String bin, String code) {
        return api(POST, OPENINGS, keeper, openingInput(bin, code), 201);
    }

    private static Map<String, Object> openingInput(String bin, String code) {
        return Map.of("specification", Map.of("materialCode", code, "materialName", "期初冷轧卷", "unit", "T"),
                "locationId", bin, "quantity", "3", "sourceNote", "上线前台账", "requestId", UUID.randomUUID());
    }

    private String location() {
        return api(POST, "/warehouse/locations", keeper, Map.of("code", "OP-" + UUID.randomUUID().toString().substring(0, 12),
                "name", "期初验收库位", "requestId", UUID.randomUUID()), 201).path("locationId").asText();
    }

    private static Map<String, Object> action(int version) {
        return Map.of("version", version, "requestId", UUID.randomUUID());
    }

    private String login(String username) {
        return api(POST, "/auth/login", null, Map.of("username", username, "password", "integration-password"), 200)
                .path("accessToken").asText();
    }

    private JsonNode api(HttpMethod method, String path, String token, Object input, int status) {
        var response = exchange(method, path, token, input);
        assertThat(response.getStatusCode().value()).as("%s %s %s", method, path, response.getBody()).isEqualTo(status);
        return response.getBody();
    }

    private ResponseEntity<JsonNode> exchange(HttpMethod method, String path, String token, Object input) {
        var headers = new HttpHeaders();
        if (token != null) headers.setBearerAuth(token);
        return client.exchange("/api/v1" + path, method, new HttpEntity<>(input, headers), JsonNode.class);
    }
}
