package com.plccontrol;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.plccontrol.WarehouseAccess.ACTOR;
import static com.plccontrol.WarehouseAccess.API_PATH;
import static com.plccontrol.WarehouseLedger.*;

@RestController
@RequestMapping(API_PATH + "/counts")
class WarehouseCounts {
    private static final String COUNT_TABLES = """
            FROM warehouse_count c JOIN warehouse_location l ON l.id = c.location_id
            JOIN workshop_user starter ON starter.id = c.started_by
            LEFT JOIN workshop_user finisher ON finisher.id = c.finished_by
            """;
    private static final String COUNT_SELECT = """
            SELECT c.*, l.code AS location_code, l.name AS location_name, l.frozen AS location_frozen,
                starter.username AS starter_name, finisher.username AS finisher_name,
                (SELECT COUNT(*) FROM warehouse_count_line cl WHERE cl.count_id = c.id) AS line_count,
                (SELECT COUNT(*) FROM warehouse_count_line cl WHERE cl.count_id = c.id AND cl.actual_quantity IS NOT NULL) AS recorded_count
            """ + COUNT_TABLES;

    enum Status { COUNTING, COMPLETED, CANCELLED }

    record Count(String countId, String number, String locationId, String locationCode, String locationName,
                 boolean locationFrozen, Status status, long version, String note, String startedBy, String startedByName,
                 String startedAt, String finishedBy, String finishedByName, String finishedAt, String cancelReason,
                 long lineCount, long recordedCount) {}
    record CountLine(String countLineId, String batchId, String deliveryNo, MaterialSpecification specification,
                     String bookQuantity, String actualQuantity, String reason) {
        boolean hasDifference() {
            return actualQuantity != null && !bookQuantity.equals(actualQuantity);
        }
    }
    record ReceiptNote(String receiptId, String contractLineId, String deliveryNo, String materialName,
                       String unit, String quantity, String note) {
        ReceiptLineKey key() { return new ReceiptLineKey(receiptId, contractLineId); }
    }
    record Detail(Count count, List<CountLine> lines, List<ReceiptNote> pendingReceiptNotes) {}

    private record ReceiptLineKey(String receiptId, String contractLineId) {}
    private record StartInput(String locationId, String requestId, String note) {
        static StartInput read(JsonNode body) {
            PlanDraft.requireObject(body, Set.of("locationId", "requestId", "note"), "");
            return new StartInput(id(body, "locationId", ""), id(body, "requestId", ""),
                    PlanDraft.text(body, "note", "", 200, false));
        }
    }
    private record LineInput(String countLineId, BigDecimal actualQuantity, String reason) {}
    private record NoteInput(String receiptId, String contractLineId, BigDecimal quantity, String note) {
        ReceiptLineKey key() { return new ReceiptLineKey(receiptId, contractLineId); }
    }
    private record SaveInput(long version, String requestId, List<LineInput> countedLines, List<NoteInput> pendingReceiptNotes) {
        static SaveInput read(JsonNode body) {
            PlanDraft.requireObject(body, Set.of("version", "requestId", "countedLines", "pendingReceiptNotes"), "");
            return new SaveInput(PlanDraft.readVersion(body, true), id(body, "requestId", ""),
                    readCountedLines(body), readPendingNotes(body));
        }
    }
    private record FinishInput(long version, String requestId, String reason) {
        static FinishInput read(JsonNode body, boolean cancelling) {
            PlanDraft.requireObject(body, cancelling ? Set.of("version", "requestId", "reason") : Set.of("version", "requestId"), "");
            return new FinishInput(PlanDraft.readVersion(body, true), id(body, "requestId", ""),
                    PlanDraft.text(body, "reason", "", 200, cancelling));
        }
    }

    private final JdbcClient db;
    private final WarehouseLedger ledger;
    private final WarehouseInbounds inbounds;

    WarehouseCounts(JdbcClient db, WarehouseLedger ledger, WarehouseInbounds inbounds) {
        this.db = db;
        this.ledger = ledger;
        this.inbounds = inbounds;
    }

    @GetMapping
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Page<Count> list(@RequestParam(required = false) UUID locationId, @RequestParam(required = false) Status status,
                     @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int size) {
        validatePage(page, size);
        String filter = " WHERE (:locationId IS NULL OR c.location_id = :locationId) AND (:status IS NULL OR c.status = :status)";
        String location = locationId == null ? null : locationId.toString();
        String state = status == null ? null : status.name();
        long total = db.sql("SELECT COUNT(*) FROM warehouse_count c" + filter)
                .param("locationId", location).param("status", state).query(Long.class).single();
        var counts = paginate(db.sql(COUNT_SELECT + filter + " ORDER BY c.started_at DESC, c.id DESC")
                .param("locationId", location).param("status", state), page, size).query(this::mapCount).list();
        return new Page<>(counts, page, size, total);
    }

    @GetMapping("/{countId}")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Detail get(@PathVariable UUID countId) {
        return detail(count(countId.toString()));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Detail start(@RequestAttribute(ACTOR) String actor, @RequestBody JsonNode body) {
        var input = StartInput.read(body);
        ledger.lock();
        return ledger.replay(actor, "START_COUNT", "", input.requestId(), input, Detail.class).orElseGet(() -> {
            var active = db.sql("SELECT id FROM warehouse_count WHERE active_location_id = ?")
                    .param(input.locationId()).query(String.class).optional();
            if (active.isPresent()) throw new ApiError(409, "ACTIVE_COUNT_EXISTS", "该库位已有正在进行的盘点")
                    .with("countId", active.get()).with("locationId", input.locationId());
            ledger.requireOpenLocation(input.locationId());
            String id = UUID.randomUUID().toString();
            String number = "PD-" + id.replace("-", "").toUpperCase(Locale.ROOT);
            db.sql("""
                    INSERT INTO warehouse_count(id, number, location_id, status, version, note, started_by, started_at)
                    VALUES (?, ?, ?, 'COUNTING', 1, ?, ?, UTC_TIMESTAMP(6))
                    """).params(Arrays.asList(id, number, input.locationId(), input.note(), actor)).update();
            ledger.setLocationFrozen(input.locationId(), true);
            db.sql("""
                    INSERT INTO warehouse_count_line(id, count_id, batch_id, book_quantity)
                    SELECT UUID(), ?, batch_id, SUM(quantity) FROM warehouse_stock_movement
                    WHERE location_id = ? GROUP BY batch_id HAVING SUM(quantity) > 0
                    """).params(id, input.locationId()).update();
            return ledger.remember(actor, "START_COUNT", "", input.requestId(), input, detail(count(id)));
        });
    }

    @PutMapping("/{countId}")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Detail save(@PathVariable UUID countId, @RequestAttribute(ACTOR) String actor, @RequestBody JsonNode body) {
        var input = SaveInput.read(body);
        String id = countId.toString();
        ledger.lock();
        return ledger.replay(actor, "SAVE_COUNT", id, input.requestId(), input, Detail.class).orElseGet(() -> {
            var current = count(id);
            requireCounting(current, input.version());
            saveLines(id, input.countedLines());
            if (input.pendingReceiptNotes() != null) saveNotes(id, input.pendingReceiptNotes());
            db.sql("UPDATE warehouse_count SET version = version + 1 WHERE id = ?").param(id).update();
            return ledger.remember(actor, "SAVE_COUNT", id, input.requestId(), input, detail(count(id)));
        });
    }

    @PostMapping("/{countId}/submit")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Detail submit(@PathVariable UUID countId, @RequestAttribute(ACTOR) String actor, @RequestBody JsonNode body) {
        return finish(countId.toString(), actor, FinishInput.read(body, false), Status.COMPLETED, "COMPLETE_COUNT");
    }

    @PostMapping("/{countId}/cancel")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Detail cancel(@PathVariable UUID countId, @RequestAttribute(ACTOR) String actor, @RequestBody JsonNode body) {
        return finish(countId.toString(), actor, FinishInput.read(body, true), Status.CANCELLED, "CANCEL_COUNT");
    }

    private Detail finish(String id, String actor, FinishInput input, Status next, String action) {
        ledger.lock();
        return ledger.replay(actor, action, id, input.requestId(), input, Detail.class).orElseGet(() -> {
            var current = count(id);
            if (next == Status.CANCELLED && !current.startedBy().equals(actor)) {
                throw new ApiError(403, "FORBIDDEN", "仅发起人可以取消盘点");
            }
            requireCounting(current, input.version());
            var lines = lines(id);
            if (next == Status.COMPLETED) {
                if (current.recordedCount() != current.lineCount()) throw new ApiError(409, "COUNT_INCOMPLETE", "请逐行填写全部实盘数量")
                        .with("missingLineCount", current.lineCount() - current.recordedCount());
                if (lines.stream().anyMatch(CountLine::hasDifference)) {
                    throw new ApiError(409, "COUNT_HAS_DIFFERENCES", "存在账实差异，无法按零差异完成");
                }
            }
            db.sql("""
                    UPDATE warehouse_count SET status = ?, version = version + 1, finished_by = ?,
                        finished_at = UTC_TIMESTAMP(6), cancel_reason = ? WHERE id = ?
                    """).params(Arrays.asList(next.name(), actor, input.reason(), id)).update();
            ledger.setLocationFrozen(current.locationId(), false);
            return ledger.remember(actor, action, id, input.requestId(), input, detail(count(id)));
        });
    }

    private void saveLines(String id, List<LineInput> counted) {
        if (counted.isEmpty()) return;
        var snapshot = lines(id).stream().collect(Collectors.toMap(CountLine::countLineId, Function.identity()));
        for (int index = 0; index < counted.size(); index++) {
            var input = counted.get(index);
            var line = snapshot.get(input.countLineId());
            if (line == null) throw ApiError.field("countedLines[" + index + "].countLineId", "该盘点单没有这条账面明细");
            var actual = input.actualQuantity();
            boolean differs = actual != null && actual.compareTo(new BigDecimal(line.bookQuantity())) != 0;
            if (differs && input.reason() == null) throw ApiError.field("countedLines[" + index + "].reason", "实盘有差异时须填写原因");
            db.sql("UPDATE warehouse_count_line SET actual_quantity = ?, reason = ? WHERE id = ? AND count_id = ?")
                    .params(Arrays.asList(actual, differs ? input.reason() : null, input.countLineId(), id)).update();
        }
    }

    private void saveNotes(String countId, List<NoteInput> input) {
        var existing = notes(countId).stream().collect(Collectors.toMap(ReceiptNote::key, Function.identity()));
        var sourceReceipts = new HashMap<String, WarehouseInbounds.PendingReceipt>();
        var replacements = new ArrayList<ReceiptNote>();
        for (int index = 0; index < input.size(); index++) {
            var note = input.get(index);
            var saved = existing.get(note.key());
            if (saved != null && saved.quantity().equals(quantity(note.quantity()))) {
                replacements.add(new ReceiptNote(saved.receiptId(), saved.contractLineId(), saved.deliveryNo(),
                        saved.materialName(), saved.unit(), saved.quantity(), note.note()));
                continue;
            }
            // These are observations, never reservations. Read current sources without taking purchase row locks.
            var receipt = sourceReceipts.computeIfAbsent(note.receiptId(), key -> inbounds.pendingDetail(UUID.fromString(key)));
            var line = receipt.lines().stream().filter(item -> item.contractLineId().equals(note.contractLineId())).findFirst();
            if (line.isEmpty() || note.quantity().compareTo(new BigDecimal(line.get().remainingQuantity())) > 0) {
                throw ApiError.field("pendingReceiptNotes[" + index + "].quantity", "须引用正式到货明细，且数量不能超过待入库余量");
            }
            var spec = line.get().specification();
            replacements.add(new ReceiptNote(note.receiptId(), note.contractLineId(), receipt.receipt().deliveryNo(),
                    spec.materialName(), spec.unit(), quantity(note.quantity()), note.note()));
        }
        db.sql("DELETE FROM warehouse_count_receipt_note WHERE count_id = ?").param(countId).update();
        for (var note : replacements) {
            db.sql("""
                    INSERT INTO warehouse_count_receipt_note(count_id, receipt_id, contract_line_id, delivery_no, material_name,
                        unit, quantity, note) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """).params(countId, note.receiptId(), note.contractLineId(), note.deliveryNo(), note.materialName(),
                    note.unit(), new BigDecimal(note.quantity()), note.note()).update();
        }
    }

    private static List<LineInput> readCountedLines(JsonNode body) {
        if (!body.has("countedLines")) return List.of();
        var rows = body.path("countedLines");
        if (!rows.isArray()) throw ApiError.field("countedLines", "须为数组");
        var result = new ArrayList<LineInput>();
        var ids = new HashSet<String>();
        for (int index = 0; index < rows.size(); index++) {
            var row = rows.get(index);
            String prefix = "countedLines[" + index + "].";
            PlanDraft.requireObject(row, Set.of("countLineId", "actualQuantity", "reason"), prefix);
            String id = id(row, "countLineId", prefix);
            if (!ids.add(id)) throw ApiError.field(prefix + "countLineId", "同一盘点明细不能重复登记");
            var actual = row.path("actualQuantity").isNull() ? null : PlanDraft.decimal(row, "actualQuantity", prefix, true, false).setScale(3);
            result.add(new LineInput(id, actual, PlanDraft.text(row, "reason", prefix, 200, false)));
        }
        return List.copyOf(result);
    }

    private static List<NoteInput> readPendingNotes(JsonNode body) {
        if (!body.has("pendingReceiptNotes")) return null;
        var rows = body.path("pendingReceiptNotes");
        if (!rows.isArray()) throw ApiError.field("pendingReceiptNotes", "须为数组");
        var result = new ArrayList<NoteInput>();
        var keys = new HashSet<ReceiptLineKey>();
        for (int index = 0; index < rows.size(); index++) {
            var row = rows.get(index);
            String prefix = "pendingReceiptNotes[" + index + "].";
            PlanDraft.requireObject(row, Set.of("receiptId", "contractLineId", "quantity", "note"), prefix);
            var note = new NoteInput(id(row, "receiptId", prefix), id(row, "contractLineId", prefix),
                    PlanDraft.decimal(row, "quantity", prefix, true, true).setScale(3), PlanDraft.text(row, "note", prefix, 200, true));
            if (!keys.add(note.key())) throw ApiError.field(prefix + "contractLineId", "同一到货明细只能登记一条备注");
            result.add(note);
        }
        return List.copyOf(result);
    }

    private static String id(JsonNode node, String name, String prefix) {
        return PlanDraft.readId(node, name, prefix, true).toString();
    }

    private static void requireCounting(Count count, long version) {
        if (count.version() != version) throw new ApiError(409, "VERSION_CONFLICT", "盘点单已更新，请刷新").with("version", count.version());
        if (count.status() != Status.COUNTING) throw new ApiError(409, "COUNT_NOT_ACTIVE", "该盘点已经结束");
    }

    private Count count(String id) {
        return db.sql(COUNT_SELECT + " WHERE c.id = ?").param(id).query(this::mapCount).optional()
                .orElseThrow(() -> new ApiError(404, "COUNT_NOT_FOUND", "找不到盘点单"));
    }

    private Count mapCount(ResultSet row, int index) throws SQLException {
        return new Count(row.getString("id"), row.getString("number"), row.getString("location_id"),
                row.getString("location_code"), row.getString("location_name"), row.getBoolean("location_frozen"),
                Status.valueOf(row.getString("status")), row.getLong("version"), row.getString("note"),
                row.getString("started_by"), row.getString("starter_name"), utc(row, "started_at"), row.getString("finished_by"),
                row.getString("finisher_name"), utc(row, "finished_at"), row.getString("cancel_reason"),
                row.getLong("line_count"), row.getLong("recorded_count"));
    }

    private Detail detail(Count count) {
        return new Detail(count, lines(count.countId()), notes(count.countId()));
    }

    private List<CountLine> lines(String id) {
        return db.sql("""
                SELECT cl.id, cl.batch_id, cl.book_quantity, cl.actual_quantity, cl.reason,
                    b.material_name, b.specification, r.delivery_no
                FROM warehouse_count_line cl JOIN warehouse_batch b ON b.id = cl.batch_id
                    JOIN purchase_receipt r ON r.id = b.receipt_id
                WHERE cl.count_id = ? ORDER BY b.material_name, r.delivery_no, cl.id
                """).param(id).query((row, index) -> {
            var actual = row.getBigDecimal("actual_quantity");
            return new CountLine(row.getString("id"), row.getString("batch_id"), row.getString("delivery_no"),
                    ledger.specification(row, "specification"), quantity(row.getBigDecimal("book_quantity")),
                    actual == null ? null : quantity(actual), row.getString("reason"));
        }).list();
    }

    private List<ReceiptNote> notes(String id) {
        return db.sql("""
                SELECT receipt_id, contract_line_id, delivery_no, material_name, unit, quantity, note
                FROM warehouse_count_receipt_note WHERE count_id = ? ORDER BY delivery_no, receipt_id, contract_line_id
                """).param(id).query((row, index) -> new ReceiptNote(row.getString("receipt_id"), row.getString("contract_line_id"),
                row.getString("delivery_no"), row.getString("material_name"), row.getString("unit"),
                quantity(row.getBigDecimal("quantity")), row.getString("note"))).list();
    }
}
