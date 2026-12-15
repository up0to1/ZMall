package com.hmall.trade.service;

import com.hmall.common.exception.BadRequestException;
import com.hmall.common.exception.ForbiddenException;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class ComplaintService {
    private static final String SCOPE = " FROM order_dispute d JOIN order_store_package p ON p.id=d.package_id"
            + " JOIN `order` o ON o.id=p.order_id AND o.user_id=d.buyer_id";
    private static final Set<String> PHASES = Set.of("OPEN","REVIEW","WAIT_BUYER","WAIT_MERCHANT","DECIDED","CLOSED");
    private static final Set<String> DECISIONS = Set.of("UPHOLD", "DISMISS", "MEDIATE");
    private final JdbcTemplate jdbc;

    @Transactional(readOnly=true)
    public Map<String,Object> page(Long orderId, Long merchantId, String kind, String phase, int page) {
        if (page < 1 || page > 10000 || (kind != null && !Set.of("complaint","aftersales","delivery").contains(kind))
                || (phase != null && !PHASES.contains(phase))) throw new BadRequestException("查询条件无效");
        String current = "IF(d.status='CLOSED','CLOSED',COALESCE(lastStep.phase,'OPEN'))";
        String sql = "SELECT CAST(d.id AS CHAR) AS id,CAST(p.order_id AS CHAR) AS orderId,"
                + "CAST(p.id AS CHAR) AS packageId,CAST(p.merchant_id AS CHAR) AS merchantId,"
                + "d.kind,d.description,d.evidence,d.status,d.resolution,d.created_at AS createdAt,"
                + "p.paid_amount AS paidAmount,p.refunded_amount AS refundedAmount" + SCOPE
                + " LEFT JOIN order_dispute_step lastStep ON lastStep.dispute_id=d.id AND lastStep.revision="
                + "(SELECT MAX(s.revision) FROM order_dispute_step s WHERE s.dispute_id=d.id)"
                + " WHERE (? IS NULL OR p.order_id=?) AND (? IS NULL OR p.merchant_id=?)"
                + " AND (? IS NULL OR d.kind=?) AND (? IS NULL OR " + current + "=?)"
                + " ORDER BY (d.status='OPEN') DESC,d.id DESC LIMIT 26 OFFSET ?";
        var rows = jdbc.queryForList(sql,orderId,orderId,merchantId,merchantId,kind,kind,phase,phase,(page-1)*25);
        boolean more = rows.size()>25;
        if (more) rows = rows.subList(0,25);
        attachSteps(jdbc, rows, false);
        if (!rows.isEmpty()) {
            Object[] ids = rows.stream().map(d -> d.get("packageId")).distinct().toArray();
            var returns = jdbc.queryForList("SELECT CAST(c.package_id AS CHAR) AS packageId,CAST(c.id AS CHAR) AS caseId,"
                    + "c.status,c.reason,c.updated_at AS updatedAt,SUM(l.requested_quantity) AS requested,"
                    + "SUM(l.received_quantity) AS received FROM order_return_case c "
                    + "JOIN order_return_case_line l ON l.case_id=c.id WHERE c.package_id IN ("
                    + String.join(",",Collections.nCopies(ids.length,"?")) + ") GROUP BY c.id ORDER BY c.id DESC",ids)
                    .stream().collect(Collectors.groupingBy(c -> c.get("packageId")));
            for (var row:rows) row.put("returns",returns.getOrDefault(row.get("packageId"),List.of()));
        }
        return Map.of("rows",rows,"hasMore",more);
    }

    // Only attach history to disputes selected by an already scoped package or platform query.
    static void attachSteps(JdbcTemplate jdbc, List<Map<String,Object>> rows, boolean merchant) {
        if (rows.isEmpty()) return;
        var ids = rows.stream().map(row -> row.get("id")).toArray();
        var steps = jdbc.queryForList("SELECT CAST(dispute_id AS CHAR) AS disputeId,revision,actor_type AS actorType,"
                + "action,phase," + (merchant ? "IF(actor_type='BUYER',NULL,note)" : "note")
                + " AS note,created_at AS createdAt FROM order_dispute_step WHERE dispute_id IN ("
                + String.join(",",Collections.nCopies(ids.length,"?")) + ") ORDER BY revision",ids)
                .stream().collect(Collectors.groupingBy(s -> s.get("disputeId")));
        for (var row:rows) {
            var history = steps.getOrDefault(row.get("id"),List.of());
            row.put("steps",history);
            row.put("revision",history.size());
            row.put("phase","CLOSED".equals(row.get("status")) ? "CLOSED"
                    : history.isEmpty() ? "OPEN" : history.get(history.size()-1).get("phase"));
        }
    }

    @Transactional
    public void respond(long orderId,long packageId,long id,long actor,boolean merchant,Integer revision,String note) {
        String owner = merchant ? "p.merchant_id=?" : "o.user_deleted=0 AND d.buyer_id=?";
        var ids = jdbc.queryForList("SELECT d.id" + SCOPE + " WHERE d.id=? AND p.order_id=? AND p.id=? AND "
                + owner + " AND d.status='OPEN' AND d.buyer_id>0 FOR UPDATE", Long.class,id,orderId,packageId,actor);
        if (ids.size()!=1) throw new ForbiddenException("该记录不可补充材料");
        append(id,actor,merchant?"MERCHANT":"BUYER",merchant?"REPLY":"EVIDENCE",revision,note);
    }

    @Transactional
    public void handle(long id,long actor,String action,Integer revision,String note) {
        if (action==null || Set.of("REPLY","EVIDENCE").contains(action)) throw new BadRequestException("处理方式无效");
        var ids = jdbc.queryForList("SELECT id FROM order_dispute WHERE id=? AND status='OPEN' FOR UPDATE",Long.class,id);
        if (ids.size()!=1) throw conflict();
        append(id,actor,"PLATFORM",action,revision,note);
        if ("CLOSE".equals(action)) {
            jdbc.update("UPDATE order_dispute SET status='CLOSED',resolution=?,resolved_at=NOW(6) WHERE id=?",note,id);
            jdbc.update("INSERT INTO order_package_event(package_id,actor_id,actor_type,action,detail)"
                    + " SELECT package_id,?,'PLATFORM','dispute-close',kind FROM order_dispute WHERE id=?",actor,id);
        }
    }

    private void append(long id,long actor,String role,String action,Integer revision,String note) {
        var last = jdbc.queryForList("SELECT revision,phase FROM order_dispute_step WHERE dispute_id=?"
                + " ORDER BY revision DESC LIMIT 1 FOR UPDATE",id);
        int expected = last.isEmpty() ? 0 : ((Number)last.get(0).get("revision")).intValue();
        if (!Objects.equals(revision,expected)) throw conflict();
        String phase = last.isEmpty() ? "OPEN" : (String)last.get(0).get("phase");
        String next = transition(phase,action);
        jdbc.update("INSERT INTO order_dispute_step(dispute_id,revision,actor_id,actor_type,action,phase,note)"
                + " VALUES(?,?,?,?,?,?,?)",id,expected+1,actor,role,action,next,note);
    }

    static String transition(String phase,String action) {
        if ("DECIDED".equals(phase) && "CLOSE".equals(action)) return "CLOSED";
        if (!Set.of("OPEN","REVIEW","WAIT_BUYER","WAIT_MERCHANT").contains(phase)) throw conflict();
        if ("EVIDENCE".equals(action)) return "WAIT_BUYER".equals(phase) ? "REVIEW" : phase;
        if ("REPLY".equals(action)) return "WAIT_MERCHANT".equals(phase) ? "REVIEW" : phase;
        if ("OPEN".equals(phase)) {
            if ("ACCEPT".equals(action)) return "REVIEW";
            throw conflict();
        }
        if ("ASK_BUYER".equals(action)) return "WAIT_BUYER";
        if ("ASK_MERCHANT".equals(action)) return "WAIT_MERCHANT";
        if (DECISIONS.contains(action)) return "DECIDED";
        throw conflict();
    }

    private static CheckoutException conflict() {
        return new CheckoutException(409,"DISPUTE_CHANGED","案件状态或材料已变化，请刷新核对后再操作");
    }
}
