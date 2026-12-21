package com.plccontrol;

import com.fasterxml.jackson.annotation.JsonInclude;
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
import static com.plccontrol.WarehouseAccess.COUNTS;
import static com.plccontrol.WarehouseAccess.PRINCIPAL;
import static com.plccontrol.WarehouseLedger.*;

@RestController
@RequestMapping(COUNTS)
class WarehouseCounts {
    private static final String COUNT_TABLES = """
            FROM warehouse_count c JOIN warehouse_location l ON l.id = c.location_id
            JOIN workshop_user starter ON starter.id = c.started_by
            LEFT JOIN workshop_user finisher ON finisher.id = c.finished_by
            LEFT JOIN warehouse_count_submission submission ON submission.count_id = c.id
            LEFT JOIN workshop_user submitter ON submitter.id = submission.actor_id
            """;
    private static final String COUNT_SELECT = """
            SELECT c.*, l.code AS location_code, l.name AS location_name, l.frozen AS location_frozen,
                starter.username AS starter_name, finisher.username AS finisher_name,
                submission.actor_id AS submitted_by, submission.submitted_at, submitter.username AS submitter_name,
                (SELECT COUNT(*) FROM warehouse_count_line cl WHERE cl.count_id = c.id) AS line_count,
                (SELECT COUNT(*) FROM warehouse_count_line cl WHERE cl.count_id = c.id AND cl.actual_quantity IS NOT NULL) AS recorded_count
            """ + COUNT_TABLES;

    enum Status { COUNTING, PENDING_REVIEW, COMPLETED, APPROVED, REJECTED, CANCELLED }
    enum Decision { APPROVE, REJECT }

    record Count(String countId, String number, String locationId, String locationCode, String locationName,
                 boolean locationFrozen, Status status, long version, String note, String startedBy, String startedByName,
                 String startedAt, String finishedBy, String finishedByName, String finishedAt, String cancelReason,
                 String submittedBy, String submittedByName, String submittedAt,
                 long lineCount, long recordedCount) {}
    record CountLine(String countLineId, String batchId, String deliveryNo, String originCountNumber, MaterialSpecification specification,
                     String bookQuantity, String actualQuantity, String reason) {
        boolean hasDifference() {
            return actualQuantity != null && !bookQuantity.equals(actualQuantity);
        }
    }
    record ReceiptNote(String receiptId, String contractLineId, String deliveryNo, String materialName,
                       String unit, String quantity, String note) {
        ReceiptLineKey key() { return new ReceiptLineKey(receiptId, contractLineId); }
    }
    record ExtraLine(String extraLineId, MaterialSpecification specification, String actualQuantity, String reason, String batchId) {}
    record Review(String reviewerId, String reviewerName, Decision decision, String reason, String reviewedAt) {}
    record Detail(Count count, List<CountLine> lines, List<ReceiptNote> pendingReceiptNotes, List<ExtraLine> extraLines,
                  Review review, List<Movement> adjustments) {
        Detail {
            if (extraLines == null) extraLines = List.of();
            if (adjustments == null) adjustments = List.of();
        }
    }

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
    private record ExtraInput(MaterialSpecification specification, @JsonInclude(JsonInclude.Include.NON_NULL) UUID specificationId,
                              BigDecimal actualQuantity, String reason) {}
    private record SaveInput(long version, String requestId, List<LineInput> countedLines, List<NoteInput> pendingReceiptNotes,
                             @JsonInclude(JsonInclude.Include.NON_NULL) List<ExtraInput> extraLines) {
        static SaveInput read(JsonNode body) {
            PlanDraft.requireObject(body, Set.of("version", "requestId", "countedLines", "pendingReceiptNotes", "extraLines"), "");
            return new SaveInput(PlanDraft.readVersion(body, true), id(body, "requestId", ""),
                    readCountedLines(body), readPendingNotes(body), readExtraLines(body));
        }
    }
    private record FinishInput(long version, String requestId, String reason) {
        static FinishInput read(JsonNode body, boolean cancelling) {
            PlanDraft.requireObject(body, cancelling ? Set.of("version", "requestId", "reason") : Set.of("version", "requestId"), "");
            return new FinishInput(PlanDraft.readVersion(body, true), id(body, "requestId", ""),
                    PlanDraft.text(body, "reason", "", 200, cancelling));
        }
    }
    private record ReviewInput(long version, String requestId, Decision decision, String reason) {
        static ReviewInput read(JsonNode body) {
            PlanDraft.requireObject(body, Set.of("version", "requestId", "decision", "reason"), "");
            var decision = switch (PlanDraft.text(body, "decision", "", 12, true)) {
                case "APPROVE" -> Decision.APPROVE;
                case "REJECT" -> Decision.REJECT;
                default -> throw ApiError.field("decision", "请选择通过或驳回");
            };
            return new ReviewInput(PlanDraft.readVersion(body, true), id(body, "requestId", ""), decision,
                    PlanDraft.text(body, "reason", "", 200, decision == Decision.REJECT));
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
    Page<Count> list(@RequestAttribute(PRINCIPAL) Access.Principal principal,
                     @RequestParam(required = false) UUID locationId, @RequestParam(required = false) Status status,
                     @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int size) {
        validatePage(page, size);
        String filter = " WHERE (:locationId IS NULL OR c.location_id = :locationId) AND (:status IS NULL OR c.status = :status)"
                + (principal.hasRole(Access.WAREHOUSE_KEEPER) ? "" : " AND submission.count_id IS NOT NULL");
        String location = locationId == null ? null : locationId.toString();
        String state = status == null ? null : status.name();
        long total = db.sql("SELECT COUNT(*) " + COUNT_TABLES + filter)
                .param("locationId", location).param("status", state).query(Long.class).single();
        var counts = paginate(db.sql(COUNT_SELECT + filter + " ORDER BY c.started_at DESC, c.id DESC")
                .param("locationId", location).param("status", state), page, size).query(this::mapCount).list();
        return new Page<>(counts, page, size, total);
    }

    @GetMapping("/{countId}")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Detail get(@PathVariable UUID countId, @RequestAttribute(PRINCIPAL) Access.Principal principal) {
        var current = count(countId.toString());
        if (!principal.hasRole(Access.WAREHOUSE_KEEPER) && current.submittedBy() == null) {
            throw new ApiError(404, "COUNT_NOT_FOUND", "找不到待审或已审核的盘点单");
        }
        return detail(current);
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
            if (input.extraLines() != null) saveExtras(id, input.extraLines());
            db.sql("UPDATE warehouse_count SET version = version + 1 WHERE id = ?").param(id).update();
            return ledger.remember(actor, "SAVE_COUNT", id, input.requestId(), input, detail(count(id)));
        });
    }

    @PostMapping("/{countId}/submit")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Detail submit(@PathVariable UUID countId, @RequestAttribute(ACTOR) String actor, @RequestBody JsonNode body) {
        String id = countId.toString();
        var input = FinishInput.read(body, false);
        String action = "COMPLETE_COUNT";
        ledger.lock();
        return ledger.replay(actor, action, id, input.requestId(), input, Detail.class).orElseGet(() -> {
            var current = count(id);
            requireCounting(current, input.version());
            if (current.recordedCount() != current.lineCount()) throw new ApiError(409, "COUNT_INCOMPLETE", "请逐行填写全部实盘数量")
                    .with("missingLineCount", current.lineCount() - current.recordedCount());
            if (lines(id).stream().anyMatch(CountLine::hasDifference) || !extras(id).isEmpty()) {
                db.sql("INSERT INTO warehouse_count_submission(count_id, actor_id, submitted_at) VALUES (?, ?, UTC_TIMESTAMP(6))")
                        .params(id, actor).update();
                db.sql("UPDATE warehouse_count SET status = 'PENDING_REVIEW', version = version + 1 WHERE id = ?")
                        .param(id).update();
            } else close(current, actor, Status.COMPLETED, null);
            return ledger.remember(actor, action, id, input.requestId(), input, detail(count(id)));
        });
    }

    @PostMapping("/{countId}/cancel")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Detail cancel(@PathVariable UUID countId, @RequestAttribute(ACTOR) String actor, @RequestBody JsonNode body) {
        String id = countId.toString();
        var input = FinishInput.read(body, true);
        String action = "CANCEL_COUNT";
        ledger.lock();
        return ledger.replay(actor, action, id, input.requestId(), input, Detail.class).orElseGet(() -> {
            var current = count(id);
            if (!current.startedBy().equals(actor)) {
                throw new ApiError(403, "FORBIDDEN", "仅发起人可以取消盘点");
            }
            requireCounting(current, input.version());
            close(current, actor, Status.CANCELLED, input.reason());
            return ledger.remember(actor, action, id, input.requestId(), input, detail(count(id)));
        });
    }

    @PostMapping("/{countId}/review")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Detail review(@PathVariable UUID countId, @RequestAttribute(ACTOR) String actor, @RequestBody JsonNode body) {
        String id = countId.toString();
        var input = ReviewInput.read(body);
        String action = "REVIEW_COUNT";
        ledger.lock();
        return ledger.replay(actor, action, id, input.requestId(), input, Detail.class).orElseGet(() -> {
            var current = count(id);
            if (actor.equals(current.submittedBy())) throw new ApiError(403, "COUNT_SELF_REVIEW", "提交人不能审核自己的盘点单");
            requireVersion(current, input.version());
            if (current.status() != Status.PENDING_REVIEW || !current.locationFrozen()) {
                throw new ApiError(409, "COUNT_NOT_PENDING_REVIEW", "盘点单已处理或库位未冻结，请刷新");
            }
            boolean approved = input.decision() == Decision.APPROVE;
            if (approved) postDifferences(current, actor);
            db.sql("""
                    INSERT INTO warehouse_count_review(count_id, reviewer_id, decision, reason, reviewed_at)
                    VALUES (?, ?, ?, ?, UTC_TIMESTAMP(6))
                    """).params(Arrays.asList(id, actor, input.decision().name(), input.reason())).update();
            close(current, actor, approved ? Status.APPROVED : Status.REJECTED, null);
            return ledger.remember(actor, action, id, input.requestId(), input, detail(count(id)));
        });
    }

    private void close(Count count, String actor, Status status, String cancellationReason) {
        db.sql("""
                UPDATE warehouse_count SET status = ?, version = version + 1, finished_by = ?,
                    finished_at = UTC_TIMESTAMP(6), cancel_reason = ? WHERE id = ?
                """).params(Arrays.asList(status.name(), actor, cancellationReason, count.countId())).update();
        ledger.setLocationFrozen(count.locationId(), false);
    }

    private void postDifferences(Count count, String actor) {
        for (var line : lines(count.countId())) {
            if (!line.hasDifference()) continue;
            ledger.postCountAdjustment(count.countId(), line.batchId(), count.locationId(), new BigDecimal(line.bookQuantity()),
                    new BigDecimal(line.actualQuantity()), actor, line.reason());
        }
        for (var extra : extras(count.countId())) {
            String batch = ledger.createCountGainBatch(extra.specification());
            ledger.postCountAdjustment(count.countId(), batch, count.locationId(), BigDecimal.ZERO, new BigDecimal(extra.actualQuantity()),
                    actor, extra.reason());
            db.sql("UPDATE warehouse_count_extra SET batch_id = ? WHERE id = ?").params(batch, extra.extraLineId()).update();
        }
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
            var receipt = sourceReceipts.computeIfAbsent(note.receiptId(), inbounds::readPendingReceipt);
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

    private void saveExtras(String countId, List<ExtraInput> items) {
        db.sql("DELETE FROM warehouse_count_extra WHERE count_id = ?").param(countId).update();
        for (int index = 0; index < items.size(); index++) {
            var item = items.get(index);
            var spec = item.specification();
            if (item.specificationId() != null) {
                var registered = ledger.registeredSpecification(item.specificationId());
                if (registered.isEmpty()) throw ApiError.field("extraLines[" + index + "].specificationId", "找不到已登记的物料规格");
                spec = registered.get();
            }
            db.sql("""
                    INSERT INTO warehouse_count_extra(id, count_id, position, material_name, specification, actual_quantity, reason)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """).params(UUID.randomUUID().toString(), countId, index, spec.materialName(),
                    ledger.specificationJson(spec), item.actualQuantity(), item.reason()).update();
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

    private static List<ExtraInput> readExtraLines(JsonNode body) {
        if (!body.has("extraLines")) return null;
        var rows = body.path("extraLines");
        if (!rows.isArray()) throw ApiError.field("extraLines", "须为数组");
        var result = new ArrayList<ExtraInput>();
        for (int index = 0; index < rows.size(); index++) {
            var row = rows.get(index);
            String prefix = "extraLines[" + index + "].";
            PlanDraft.requireObject(row, Set.of("specification", "specificationId", "actualQuantity", "reason"), prefix);
            var specificationId = PlanDraft.readId(row, "specificationId", prefix, false);
            var specification = row.path("specification");
            if (specificationId != null && !specification.isMissingNode() && !specification.isNull()) {
                throw ApiError.field(prefix + "specificationId", "请选择已有规格或填写新规格");
            }
            result.add(new ExtraInput(specificationId == null ? readSpecification(specification, prefix + "specification.") : null, specificationId,
                    PlanDraft.decimal(row, "actualQuantity", prefix, true, true).setScale(3),
                    PlanDraft.text(row, "reason", prefix, 200, true)));
        }
        return List.copyOf(result);
    }

    private static MaterialSpecification readSpecification(JsonNode spec, String prefix) {
        PlanDraft.requireObject(spec, Set.of("materialName", "materialCode", "material", "grade", "unit", "widthMm", "thicknessMm",
                "widthToleranceMm", "thicknessToleranceMm"), prefix);
        return new MaterialSpecification(PlanDraft.text(spec, "materialName", prefix, 120, true),
                PlanDraft.text(spec, "materialCode", prefix, 64, true), PlanDraft.text(spec, "material", prefix, 80, false),
                PlanDraft.text(spec, "grade", prefix, 80, false), PlanDraft.text(spec, "unit", prefix, 20, true),
                dimension(spec, "widthMm", prefix, true), dimension(spec, "thicknessMm", prefix, true),
                dimension(spec, "widthToleranceMm", prefix, false), dimension(spec, "thicknessToleranceMm", prefix, false));
    }

    private static String dimension(JsonNode spec, String field, String prefix, boolean positive) {
        var value = PlanDraft.decimal(spec, field, prefix, false, positive);
        return value == null ? null : quantity(value);
    }

    private static String id(JsonNode node, String name, String prefix) {
        return PlanDraft.readId(node, name, prefix, true).toString();
    }

    private static void requireCounting(Count count, long version) {
        requireVersion(count, version);
        if (count.status() != Status.COUNTING) throw new ApiError(409, "COUNT_NOT_ACTIVE", "只有盘点中可以编辑或取消");
    }

    private static void requireVersion(Count count, long version) {
        if (count.version() != version) throw new ApiError(409, "VERSION_CONFLICT", "盘点单已更新，请刷新").with("version", count.version());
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
                row.getString("submitted_by"), row.getString("submitter_name"), utc(row, "submitted_at"),
                row.getLong("line_count"), row.getLong("recorded_count"));
    }

    private Detail detail(Count count) {
        String id = count.countId();
        var review = count.status() == Status.APPROVED || count.status() == Status.REJECTED ? readReview(id) : null;
        return new Detail(count, lines(id), notes(id), extras(id), review,
                count.status() == Status.APPROVED ? ledger.countAdjustments(id) : List.of());
    }

    private List<CountLine> lines(String id) {
        return db.sql("""
                SELECT cl.id, cl.batch_id, cl.book_quantity, cl.actual_quantity, cl.reason,
                    b.material_name, b.specification, r.delivery_no, origin.number AS origin_count_number
                FROM warehouse_count_line cl JOIN warehouse_batch b ON b.id = cl.batch_id
                    LEFT JOIN purchase_receipt r ON r.id = b.receipt_id
                    LEFT JOIN warehouse_count_extra gain ON gain.batch_id = b.id
                    LEFT JOIN warehouse_count origin ON origin.id = gain.count_id
                WHERE cl.count_id = ? ORDER BY b.material_name, COALESCE(r.delivery_no, origin.number), cl.id
                """).param(id).query((row, index) -> {
            var actual = row.getBigDecimal("actual_quantity");
            return new CountLine(row.getString("id"), row.getString("batch_id"), row.getString("delivery_no"),
                    row.getString("origin_count_number"), ledger.specification(row, "specification"), quantity(row.getBigDecimal("book_quantity")),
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

    private List<ExtraLine> extras(String id) {
        return db.sql("""
                SELECT id, material_name, specification, actual_quantity, reason, batch_id
                FROM warehouse_count_extra WHERE count_id = ? ORDER BY position
                """).param(id).query((row, index) -> new ExtraLine(row.getString("id"), ledger.specification(row, "specification"),
                quantity(row.getBigDecimal("actual_quantity")), row.getString("reason"), row.getString("batch_id"))).list();
    }

    private Review readReview(String id) {
        return db.sql("""
                SELECT review.reviewer_id, user.username, review.decision, review.reason, review.reviewed_at
                FROM warehouse_count_review review JOIN workshop_user user ON user.id = review.reviewer_id WHERE review.count_id = ?
                """).param(id).query((row, index) -> new Review(row.getString("reviewer_id"), row.getString("username"),
                Decision.valueOf(row.getString("decision")), row.getString("reason"), utc(row, "reviewed_at"))).single();
    }
}
