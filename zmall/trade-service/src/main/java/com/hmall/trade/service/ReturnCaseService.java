package com.hmall.trade.service;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.hmall.common.exception.BadRequestException;
import com.hmall.common.exception.ForbiddenException;
import com.hmall.common.utils.UserContext;
import com.hmall.trade.service.ReturnCaseWorkflow.Action;
import com.hmall.trade.service.ReturnCaseWorkflow.Actor;
import com.hmall.trade.service.ReturnCaseWorkflow.State;
import com.hmall.trade.service.StorePackageService.ReturnPackage;
import lombok.RequiredArgsConstructor;
import lombok.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class ReturnCaseService {
    private static final int HISTORY_LIMIT = 10;
    private static final int DIRECTORY_PAGE_SIZE = 10;
    private static final int DIRECTORY_MAX_PAGE = 1000;
    private static final String CASE_COLUMNS =
            "id,reason,status,version,carrier,tracking_number,created_at,updated_at";
    private static final String BUYER_CASE_SCOPE = " FROM order_return_case c "
            + "JOIN `order` parent ON parent.id=c.order_id AND parent.user_id=c.buyer_id "
            + "JOIN order_store_package parcel ON parcel.id=c.package_id AND parcel.order_id=c.order_id "
            + "AND parcel.merchant_id=c.merchant_id WHERE c.buyer_id=? AND parent.user_deleted=0";
    static final Set<Integer> SHIPPED = Set.of(3, 4, 6, 8);
    private final JdbcTemplate jdbc;
    private final StorePackageService packages;
    private final OrderReturnPaymentEvidence evidence;
    private final ReturnReceiptLedger receipts;

    @Transactional(readOnly = true)
    public Map<String, Object> buyerPage(int page, String status) {
        Long buyer = UserContext.getUser();
        if (buyer == null || buyer <= 0) throw new ForbiddenException("无权访问售后单");
        if (page < 1 || page > DIRECTORY_MAX_PAGE || status == null) throw new IllegalArgumentException();
        State filter = "all".equals(status) ? null : State.valueOf(status);
        var arguments = new ArrayList<Object>();
        arguments.add(buyer);
        if (filter != null) arguments.add(filter.name());
        arguments.add(DIRECTORY_PAGE_SIZE + 1);
        arguments.add((page - 1) * DIRECTORY_PAGE_SIZE);
        var rows = jdbc.query("SELECT c.id,c.order_id,c.package_id,c.status,c.updated_at" + BUYER_CASE_SCOPE
                        + (filter == null ? "" : " AND c.status=?") + " ORDER BY c.id DESC LIMIT ? OFFSET ?",
                (row, index) -> Map.of("case_id", Long.toString(row.getLong("id")),
                        "order_id", Long.toString(row.getLong("order_id")), "package_id", Long.toString(row.getLong("package_id")),
                        "status", row.getString("status"), "updated_at", row.getObject("updated_at", LocalDateTime.class).toString()),
                arguments.toArray());
        return Map.of("return_cases", rows.subList(0, Math.min(rows.size(), DIRECTORY_PAGE_SIZE)),
                "has_more", page < DIRECTORY_MAX_PAGE && rows.size() > DIRECTORY_PAGE_SIZE);
    }

    @Transactional(readOnly = true)
    public BuyerDetail buyerDetail(long caseId) {
        Long buyer = UserContext.getUser();
        if (buyer == null || buyer <= 0) throw new ForbiddenException("无权访问该售后单");
        if (caseId <= 0) throw invalid();
        var bindings = jdbc.query("SELECT c.order_id,c.package_id" + BUYER_CASE_SCOPE + " AND c.id=?",
                (row, index) -> new BuyerBinding(row.getLong("order_id"), row.getLong("package_id")), buyer, caseId);
        if (bindings.isEmpty()) return null;
        var binding = bindings.get(0);
        CaseView current;
        try {
            receipts.requirePackageCleared(binding.packageId, null, true);
            current = view(binding.orderId, binding.packageId, caseId);
        } catch (CheckoutException error) {
            if (!"RETURN_RECEIPT_UNCONFIRMED".equals(error.getErrorCode())) throw error;
            current = null;
        }
        return new BuyerDetail(caseId, binding.orderId, binding.packageId, current,
                receipts.recentForBuyer(binding.orderId, binding.packageId, buyer, caseId));
    }

    @Transactional(readOnly = true)
    public List<CaseView> list(long orderId, long packageId, boolean merchant) {
        packages.returnPackage(orderId, packageId, merchant, false);
        receipts.requirePackageCleared(packageId, null, true);
        var ids = jdbc.queryForList("SELECT id FROM order_return_case WHERE order_id=? AND package_id=? ORDER BY id DESC",
                Long.class, orderId, packageId);
        var views = new ArrayList<CaseView>(ids.size());
        for (long id : ids) views.add(view(orderId, packageId, id));
        return List.copyOf(views);
    }

    @Transactional(readOnly = true)
    public PackageView overview(long orderId, long packageId, boolean merchant) {
        return overview(orderId, packageId, merchant, null);
    }

    @Transactional(readOnly = true)
    public PackageView overview(long orderId, long packageId, boolean merchant, Long before) {
        var target = packages.returnPackage(orderId, packageId, merchant, false);
        receipts.requirePackageCleared(packageId, null, true);
        var ids = jdbc.queryForList("SELECT id FROM order_return_case WHERE order_id=? AND package_id=? "
                        + "AND buyer_id=? AND merchant_id=? AND (? IS NULL OR id<?) ORDER BY id DESC LIMIT ?",
                Long.class, orderId, packageId, target.order.getUserId(), target.merchantId, before, before, HISTORY_LIMIT + 1);
        var cases = new ArrayList<CaseView>();
        for (int index = 0; index < Math.min(HISTORY_LIMIT, ids.size()); index++) {
            cases.add(view(orderId, packageId, ids.get(index)));
        }
        List<AvailableLine> available = merchant || before != null ? List.of() : available(target);
        boolean mayOpen = !merchant && isShippedReturn(target) && !available.isEmpty() && !hasActiveCase(packageId);
        return new PackageView(mayOpen, mayOpen ? available : List.of(), List.copyOf(cases), ids.size() > HISTORY_LIMIT);
    }

    @Transactional(rollbackFor = Exception.class)
    public CaseView open(long orderId, long packageId, String requestKey, String reason, Map<Long, Integer> lines) {
        if (requestKey == null || !requestKey.matches("[A-Za-z0-9_.-]{8,80}")) throw invalid();
        String cleanReason = boundedText(reason, 500);
        Map<Long, Integer> quantities = quantities(lines);
        ReturnPackage target = packages.returnPackage(orderId, packageId, false, true);
        receipts.requirePackageCleared(packageId, null, false);
        Long buyer = target.order.getUserId();
        var existing = jdbc.queryForList("SELECT id FROM order_return_case WHERE package_id=? AND buyer_id=? AND request_key=?",
                Long.class, packageId, buyer, requestKey);
        if (!existing.isEmpty()) {
            CaseView previous = view(orderId, packageId, existing.get(0));
            var requested = new HashMap<Long, Integer>();
            previous.lines.forEach(line -> requested.put(line.orderDetailId, line.requestedQuantity));
            if (!previous.reason.equals(cleanReason) || !requested.equals(quantities)) {
                throw conflict("RETURN_REQUEST_CONFLICT", "此申请号的退货内容已变更，请核对原售后单");
            }
            return previous;
        }
        if (!isShippedReturn(target)) {
            throw conflict("RETURN_PACKAGE_STATE", "该包裹当前不能新建回寄售后");
        }
        if (hasActiveCase(packageId)) {
            throw conflict("RETURN_CASE_EXISTS", "该包裹已有待处理的回寄售后单");
        }
        var available = new HashMap<Long, Long>();
        for (AvailableLine line : available(target)) available.put(line.orderDetailId, line.availableQuantity);
        for (var line : quantities.entrySet()) {
            if (line.getValue() > available.getOrDefault(line.getKey(), 0L)) {
                throw conflict("RETURN_QUANTITY_CHANGED", "订单商品或可退数量不符，请刷新包裹");
            }
        }
        boolean verified;
        try {
            verified = evidence.confirmedPackage(target.order, target.id).isPresent();
        } catch (BadRequestException paymentUnverified) {
            verified = false;
        }
        State initial = ReturnCaseWorkflow.open(verified);
        long id = IdWorker.getId();
        jdbc.update("INSERT INTO order_return_case (id,order_id,package_id,buyer_id,merchant_id,request_key,reason,status) "
                        + "VALUES (?,?,?,?,?,?,?,?)", id, orderId, packageId, buyer, target.merchantId, requestKey,
                cleanReason, initial.name());
        var rows = new ArrayList<Object[]>(quantities.size());
        quantities.forEach((lineId, quantity) -> rows.add(new Object[]{id, lineId, quantity}));
        jdbc.batchUpdate("INSERT INTO order_return_case_line (case_id,order_detail_id,requested_quantity) VALUES (?,?,?)", rows);
        return view(orderId, packageId, id);
    }

    private boolean hasActiveCase(long packageId) {
        return !jdbc.queryForList("SELECT id FROM order_return_case WHERE package_id=? "
                + "AND status NOT IN ('COMPLETED','REJECTED','CANCELLED') LIMIT 1", Long.class, packageId).isEmpty();
    }

    private static boolean isShippedReturn(ReturnPackage target) {
        return SHIPPED.contains(target.status) && StorePackageService.usesReturnCaseFlow(target.order);
    }

    private List<AvailableLine> available(ReturnPackage target) {
        return jdbc.query("SELECT d.id,d.name,d.num-COALESCE((SELECT SUM(l.received_quantity) FROM order_return_case_line l "
                        + "JOIN order_return_case c ON c.id=l.case_id WHERE c.package_id=? AND l.order_detail_id=d.id),0) "
                        + "AS available FROM order_detail d WHERE d.order_id=? AND d.merchant_id=? "
                        + "HAVING available>0 ORDER BY d.id",
                (row, index) -> new AvailableLine(row.getLong("id"), row.getString("name"), row.getLong("available")),
                target.id, target.order.getId(), target.merchantId);
    }

    @Transactional(rollbackFor = Exception.class)
    public CaseView decide(long orderId, long packageId, long caseId, long expectedVersion, boolean accept) {
        return change(orderId, packageId, caseId, expectedVersion, Actor.MERCHANT,
                accept ? Action.ACCEPT : Action.REJECT, null, null);
    }

    @Transactional(rollbackFor = Exception.class)
    public CaseView waybill(long orderId, long packageId, long caseId, long expectedVersion, String carrier, String tracking) {
        String cleanCarrier = boundedText(carrier, 100);
        String cleanTracking = boundedText(tracking, 80);
        if (!cleanTracking.matches("[\\p{L}\\p{N}_.-]+")) throw invalid();
        return change(orderId, packageId, caseId, expectedVersion, Actor.BUYER, Action.SUBMIT_WAYBILL,
                cleanCarrier, cleanTracking);
    }

    @Transactional(rollbackFor = Exception.class)
    public CaseView withdraw(long orderId, long packageId, long caseId, long expectedVersion) {
        return change(orderId, packageId, caseId, expectedVersion, Actor.BUYER, Action.CANCEL, null, null);
    }

    private CaseView change(long orderId, long packageId, long caseId, long expectedVersion,
                            Actor actor, Action action, String carrier, String tracking) {
        packages.returnPackage(orderId, packageId, actor == Actor.MERCHANT, true);
        receipts.requirePackageCleared(packageId, null, false);
        CaseView existing = view(orderId, packageId, caseId);
        if (existing.version != expectedVersion) throw changed();
        State next;
        try {
            next = ReturnCaseWorkflow.change(State.valueOf(existing.status), actor, action);
        } catch (IllegalArgumentException notAllowed) {
            throw changed();
        }
        int changed = jdbc.update("UPDATE order_return_case SET status=?,version=version+1,"
                        + "carrier=COALESCE(?,carrier),tracking_number=COALESCE(?,tracking_number) WHERE id=? AND version=?",
                next.name(), carrier, tracking, caseId, expectedVersion);
        if (changed != 1) throw changed();
        return view(orderId, packageId, caseId);
    }

    CaseView view(long orderId, long packageId, long caseId) {
        List<LineView> lines = jdbc.query("SELECT l.order_detail_id,l.requested_quantity,l.received_quantity "
                        + "FROM order_return_case_line l JOIN order_return_case c ON c.id=l.case_id "
                        + "WHERE c.order_id=? AND c.package_id=? AND c.id=? ORDER BY l.order_detail_id",
                (row, index) -> new LineView(row.getLong("order_detail_id"), row.getInt("requested_quantity"),
                        row.getInt("received_quantity")), orderId, packageId, caseId);
        var views = jdbc.query("SELECT " + CASE_COLUMNS + " FROM order_return_case WHERE order_id=? AND package_id=? AND id=?",
                (row, index) -> new CaseView(row.getLong("id"), row.getString("reason"), row.getString("status"),
                        row.getLong("version"), row.getString("carrier"), row.getString("tracking_number"),
                        row.getObject("created_at", LocalDateTime.class), row.getObject("updated_at", LocalDateTime.class),
                        List.copyOf(lines), null), orderId, packageId, caseId);
        if (views.size() != 1) throw new CheckoutException(404, "RETURN_CASE_NOT_FOUND", "售后单不存在");
        var result = views.get(0);
        if (!State.REJECTED.name().equals(result.status)) return result;
        var notes = jdbc.queryForList("SELECT note FROM order_return_case_resolution WHERE case_id=? AND decision='CLOSE'",
                String.class, caseId);
        return notes.isEmpty() ? result : result.withClosureNote(notes.get(0));
    }

    static Map<Long, Integer> quantities(Map<Long, Integer> lines) {
        if (lines == null || lines.isEmpty() || lines.size() > 100) throw invalid();
        for (var line : lines.entrySet()) {
            if (line.getKey() == null || line.getKey() <= 0 || line.getValue() == null || line.getValue() <= 0) {
                throw invalid();
            }
        }
        return Map.copyOf(lines);
    }

    private static String boundedText(String text, int max) {
        if (text == null || text.isBlank() || text.strip().length() > max
                || text.strip().codePoints().anyMatch(Character::isISOControl)) throw invalid();
        return text.strip();
    }

    private static CheckoutException invalid() {
        return new CheckoutException(400, "RETURN_CASE_INVALID", "请核对售后信息后提交");
    }

    private static CheckoutException changed() {
        return conflict("RETURN_CASE_STATE_CHANGED", "售后单已更新或不允许此操作，请刷新后核对");
    }

    private static CheckoutException conflict(String code, String message) {
        return new CheckoutException(409, code, message);
    }

    @Value
    private static class BuyerBinding {
        long orderId;
        long packageId;
    }

    @Value
    public static class BuyerDetail {
        long caseId;
        long orderId;
        long packageId;
        CaseView returnCase;
        ReturnReceiptLedger.BuyerHistory refunds;
    }

    @Value
    public static class PackageView {
        boolean canOpen;
        List<AvailableLine> availableLines;
        List<CaseView> cases;
        boolean truncated;
    }

    @Value
    public static class AvailableLine {
        long orderDetailId;
        String title;
        long availableQuantity;
    }

    @Value
    public static class CaseView {
        long id;
        String reason;
        String status;
        long version;
        String carrier;
        String trackingNumber;
        LocalDateTime createdAt;
        LocalDateTime updatedAt;
        List<LineView> lines;
        @lombok.With String closureNote;
    }

    @Value
    public static class LineView {
        long orderDetailId;
        int requestedQuantity;
        int receivedQuantity;
    }
}
