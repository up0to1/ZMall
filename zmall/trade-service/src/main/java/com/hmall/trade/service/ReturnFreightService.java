package com.hmall.trade.service;

import com.hmall.common.exception.BadRequestException;
import com.hmall.common.exception.ForbiddenException;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class ReturnFreightService {
    private final JdbcTemplate jdbc;
    private final StorePackageService packages;

    private static final String WAYBILL = "SHA2(JSON_ARRAY(c.carrier,c.tracking_number),256)";
    private static final String CASE_SQL = "SELECT c.status,c.version," + WAYBILL + " AS waybill,"
            + "f.amount_minor,f.state FROM order_return_case c LEFT JOIN order_return_freight f "
            + "ON f.case_id=c.id AND f.waybill_hash=" + WAYBILL
            + " WHERE c.id=? AND c.order_id=? AND c.package_id=? AND c.tracking_number IS NOT NULL";

    @Transactional(readOnly = true)
    public Map<String,Object> read(long orderId, long packageId, long caseId, boolean merchant) {
        packages.returnPackage(orderId, packageId, merchant, false);
        return summary(current(orderId, packageId, caseId));
    }

    @Transactional
    public Map<String,Object> submit(long orderId, long packageId, long caseId, long version, int amount,
                                     Boolean accept, Long signedActor) {
        boolean merchant = accept != null;
        var target = packages.returnPackage(orderId, packageId, merchant, true);
        var row = current(orderId, packageId, caseId);
        if (amount <= 0 || version != ((Number)row.get("version")).longValue()
                || !Set.of("AWAITING_RECEIPT","PARTIALLY_RECEIVED","COMPLETED").contains(row.get("status"))) {
            throw new BadRequestException("请刷新售后状态并核对回寄运费");
        }
        String state = (String)row.get("state");
        String hash = (String)row.get("waybill");
        if (merchant) {
            long actor = signedActor == null ? target.merchantId : signedActor;
            if (actor == target.order.getUserId() || jdbc.queryForList(
                    "SELECT s.user_id FROM `hm-social`.shop s JOIN `hm-user`.`user` u ON u.id=s.user_id "
                    + "WHERE s.id=? AND s.user_id=? AND u.role=2 AND u.status=1 FOR SHARE",
                    Long.class, target.merchantId, actor).size() != 1) {
                throw new ForbiddenException("仅店主可确认本人钱包承担的运费");
            }
            String next = accept ? "APPROVED" : "DECLINED";
            if (jdbc.update("UPDATE order_return_freight SET state=?,confirmed_by=?,confirmed_at=NOW(6) "
                    + "WHERE case_id=? AND state='REQUESTED' AND waybill_hash=? AND amount_minor=?",
                    next, actor, caseId, hash, amount) != 1) {
                throw new BadRequestException("运费申请已变更，请刷新核对");
            }
        } else {
            if (state != null && !"DECLINED".equals(state)) {
                if (amount == ((Number)row.get("amount_minor")).intValue()) return summary(row);
                throw new BadRequestException("本运单已有运费申请");
            }
            // A changed waybill always needs a fresh, explicit approval.
            jdbc.update("INSERT INTO order_return_freight(case_id,waybill_hash,amount_minor,state) "
                    + "VALUES(?,?,?,'REQUESTED') ON DUPLICATE KEY UPDATE waybill_hash=?,amount_minor=?,"
                    + "state='REQUESTED',confirmed_by=NULL,confirmed_at=NULL", caseId, hash, amount, hash, amount);
        }
        return summary(current(orderId, packageId, caseId));
    }

    private Map<String,Object> current(long orderId, long packageId, long caseId) {
        var rows = jdbc.queryForList(CASE_SQL, caseId, orderId, packageId);
        if (rows.size() != 1) throw new BadRequestException("请核对回寄运单");
        return rows.get(0);
    }

    private Map<String,Object> summary(Map<String,Object> row) {
        if (row.get("state") == null) return Map.of("state","NONE");
        return Map.of("state",row.get("state"), "amountMinor",row.get("amount_minor"));
    }
}
