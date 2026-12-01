package com.hmall.user.mapper;

import com.hmall.user.domain.po.UserBalanceLedger;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface UserBalanceLedgerMapper {

    @Select("SELECT id, user_id AS userId, business_key AS businessKey, operation_type AS operationType, "
            + "pay_order_id AS payOrderId, original_ledger_id AS originalLedgerId, amount, delta, "
            + "before_balance AS beforeBalance, after_balance AS afterBalance, request_hash AS requestHash, "
            + "actor_user_id AS actorUserId, correlation_id AS correlationId "
            + "FROM user_balance_ledger WHERE business_key=#{businessKey} FOR UPDATE")
    UserBalanceLedger selectByBusinessKeyForUpdate(@Param("businessKey") String businessKey);

    @Select("SELECT COALESCE(SUM(amount),0) FROM user_balance_ledger "
            + "WHERE original_ledger_id=#{originalLedgerId} AND operation_type='REFUND'")
    Long selectRefundTotalByOriginalLedgerId(@Param("originalLedgerId") Long originalLedgerId);

    @Insert("INSERT INTO user_balance_ledger (user_id,business_key,operation_type,pay_order_id,original_ledger_id,amount,delta,"
            + "before_balance,after_balance,request_hash,actor_user_id,correlation_id) "
            + "VALUES (#{userId},#{businessKey},#{operationType},#{payOrderId},#{originalLedgerId},#{amount},#{delta},"
            + "#{beforeBalance},#{afterBalance},#{requestHash},#{actorUserId},#{correlationId})")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insertLedgerEntry(UserBalanceLedger ledger);
}
