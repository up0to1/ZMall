package com.hmall.trade.service;

import com.hmall.common.exception.BadRequestException;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;

/** Platform-only projection. Never fetch free-text evidence, command payloads or authorization metadata. */
@Service
@RequiredArgsConstructor
public class OperationAuditService {
    private final JdbcTemplate jdbc;
    private static final Map<String,String> SOURCES = Map.of(
        "PACKAGE", "SELECT e.created_at,e.id,e.actor_id,p.merchant_id,p.order_id,e.action,p.id,NULL"
            + " FROM order_package_event e JOIN order_store_package p ON p.id=e.package_id",
        "COMPLAINT", "SELECT s.created_at,CONCAT(s.dispute_id,'/',s.revision),s.actor_id,p.merchant_id,p.order_id,"
            + "s.action,d.id,s.phase FROM order_dispute_step s JOIN order_dispute d ON d.id=s.dispute_id"
            + " JOIN order_store_package p ON p.id=d.package_id",
        "RETURN_INVENTORY", "SELECT a.created_at,CONCAT(a.receipt_id,'/',a.action),a.actor_id,r.merchant_id,"
            + "r.order_id,a.action,a.receipt_id,NULL FROM order_return_case_inventory_audit a"
            + " JOIN order_return_case_receipt r ON r.id=a.receipt_id",
        "RETURN_REVIEW", "SELECT a.resolved_at,a.case_id,a.actor_id,c.merchant_id,c.order_id,a.decision,a.case_id,NULL"
            + " FROM order_return_case_resolution a JOIN order_return_case c ON c.id=a.case_id",
        "GOVERNANCE", "SELECT created_at,id,actor_id,merchant_id,NULL,action,merchant_id,NULL"
            + " FROM `hm-social`.merchant_governance_audit",
        "SUPPLY", "SELECT created_at,operation_id,actor_user_id,merchant_id,NULL,operation_type,operation_id,status"
            + " FROM `hm-item`.merchant_replenishment_operations",
        "AGENT", "SELECT created_at,command_id,actor_user_id,merchant_id,NULL,action,command_id,status"
            + " FROM `hm-item`.merchant_agent_commands"
    );

    public Map<String,Object> page(Long orderId,Long merchantId,Long actorId,String source,int page) {
        if (page<1 || page>10000 || (source!=null && !SOURCES.containsKey(source))) {
            throw new BadRequestException("审计来源或页码无效");
        }
        List<Object> args = new ArrayList<>();
        List<String> parts = new ArrayList<>();
        int offset=(page-1)*25;
        for (var entry:SOURCES.entrySet()) {
            if (source!=null && !source.equals(entry.getKey())) continue;
            // MySQL 8 derived column names keep the projection identical for every source,
            // including the ASCII operation ids and case-sensitive inventory action names.
            StringBuilder sql = new StringBuilder("(SELECT '").append(entry.getKey()).append("' AS source,")
                    .append("createdAt,CAST(eventId AS CHAR CHARACTER SET utf8mb4) AS eventId,")
                    .append("CAST(actorId AS CHAR) AS actorId,CAST(merchantId AS CHAR) AS merchantId,")
                    .append("CAST(orderId AS CHAR) AS orderId,CAST(action AS CHAR CHARACTER SET utf8mb4) AS action,")
                    .append("CAST(targetId AS CHAR CHARACTER SET utf8mb4) AS targetId,")
                    .append("CAST(outcome AS CHAR CHARACTER SET utf8mb4) AS outcome FROM (")
                    .append(entry.getValue())
                    .append(") facts(createdAt,eventId,actorId,merchantId,orderId,action,targetId,outcome) WHERE 1=1");
            if (orderId!=null) { sql.append(" AND facts.orderId=?"); args.add(orderId); }
            if (merchantId!=null) { sql.append(" AND facts.merchantId=?"); args.add(merchantId); }
            if (actorId!=null) { sql.append(" AND facts.actorId=?"); args.add(actorId); }
            parts.add(sql.append(" ORDER BY createdAt DESC,eventId DESC LIMIT ?)").toString());
            args.add(offset+26);
        }
        args.add(offset);
        var rows=jdbc.queryForList("SELECT * FROM ("+String.join(" UNION ALL ",parts)
                + ") history ORDER BY createdAt DESC,source,eventId DESC LIMIT 26 OFFSET ?",args.toArray());
        return Map.of("rows", rows.size()>25 ? rows.subList(0,25) : rows, "hasMore",rows.size()>25);
    }
}
