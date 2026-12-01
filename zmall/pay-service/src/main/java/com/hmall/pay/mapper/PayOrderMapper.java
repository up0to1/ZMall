package com.hmall.pay.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hmall.pay.domain.po.PayOrder;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Select;


/**
 * <p>
 * 支付订单 Mapper 接口
 * </p>
 *
 * @author 虎哥
 * @since 2023-05-16
 */
public interface PayOrderMapper extends BaseMapper<PayOrder> {

    /** Reserve the unique business order even when payment preparation has not created a row. */
    @Insert("INSERT INTO pay_order (id, biz_order_no, pay_order_no, biz_user_id, amount, status, result_code) "
            + "VALUES (#{id}, #{orderId}, #{payNo}, #{userId}, #{amount}, 2, 'ORDER_EXPIRED') "
            + "ON DUPLICATE KEY UPDATE id=id")
    void reserveExpiredOrder(@Param("id") long id, @Param("orderId") long orderId, @Param("payNo") long payNo,
                             @Param("userId") long userId, @Param("amount") int amount);

    @Update("UPDATE pay_order SET status=2, result_code='ORDER_EXPIRED' "
            + "WHERE biz_order_no=#{orderId} AND biz_user_id=#{userId} AND amount=#{amount} "
            + "AND status IN (0,1) AND is_delete=0")
    void closeUnclaimedPayment(@Param("orderId") long orderId, @Param("userId") long userId,
                               @Param("amount") int amount);

    /** Claim the persisted payment before crossing the non-transactional wallet boundary. */
    @Update("UPDATE pay_order SET status=4, result_code='BALANCE_PROCESSING', "
            + "result_msg='余额扣款已认领，等待确认', reconcile_after=DATE_ADD(CURRENT_TIMESTAMP, INTERVAL 30 SECOND), "
            + "reconcile_attempts=0, update_time=CURRENT_TIMESTAMP "
            + "WHERE id=#{id} AND biz_user_id=#{userId} AND status=1 AND is_delete=0 "
            + "AND amount=#{amount} AND pay_channel_code=#{channelCode}")
    int claimBalancePayment(@Param("id") Long id, @Param("userId") Long userId,
                            @Param("amount") Integer amount, @Param("channelCode") String channelCode);

    /** Only the owner of a processing payment can record its outcome; terminal rows stay terminal. */
    @Update("UPDATE pay_order SET status=#{status}, result_code=#{code}, result_msg=#{message}, "
            + "pay_success_time=#{successTime}, ledger_entry_id=#{ledgerEntryId}, "
            + "balance_evidence=CASE WHEN #{status}=3 AND #{ledgerEntryId} IS NOT NULL THEN 'CONFIRMED' ELSE balance_evidence END, "
            + "reconcile_after=NULL, update_time=CURRENT_TIMESTAMP "
            + "WHERE id=#{id} AND biz_user_id=#{userId} AND status IN (4,5) AND is_delete=0 "
            + "AND COALESCE(result_code,'') NOT IN ('BALANCE_CHECKING','BALANCE_RECHECK','BALANCE_MANUAL','BALANCE_CONFLICT')")
    int transitionBalancePayment(@Param("id") Long id, @Param("userId") Long userId,
                                 @Param("status") int status, @Param("code") String code,
                                 @Param("message") String message, @Param("successTime") LocalDateTime successTime,
                                 @Param("ledgerEntryId") Long ledgerEntryId);

    String DUE = "pay_channel_code='balance' AND status IN (4,5) AND is_delete=0 "
            + "AND COALESCE(result_code,'') NOT IN ('BALANCE_MANUAL','BALANCE_CONFLICT') "
            + "AND (reconcile_after IS NULL OR reconcile_after<=CURRENT_TIMESTAMP)";

    @Select("SELECT * FROM pay_order WHERE " + DUE + " ORDER BY reconcile_after,id LIMIT 32")
    List<PayOrder> dueBalancePayments();

    @Update("UPDATE pay_order SET result_code='BALANCE_CHECKING', reconcile_attempts=reconcile_attempts+1, "
            + "reconcile_after=DATE_ADD(CURRENT_TIMESTAMP, INTERVAL 2 MINUTE) "
            + "WHERE id=#{id} AND reconcile_attempts=#{previous} AND " + DUE)
    int claimEvidenceCheck(@Param("id") Long id, @Param("previous") int previous);

    @Update("UPDATE pay_order SET status=#{status}, result_code=#{code}, result_msg=#{message}, "
            + "reconcile_after=CASE WHEN #{code}='BALANCE_RECHECK' THEN DATE_ADD(CURRENT_TIMESTAMP, INTERVAL 5 MINUTE) END, "
            + "ledger_entry_id=COALESCE(#{ledger},ledger_entry_id), balance_evidence=CASE WHEN #{status}=3 THEN 'CONFIRMED' ELSE balance_evidence END, "
            + "pay_success_time=CASE WHEN #{status}=3 THEN CURRENT_TIMESTAMP END "
            + "WHERE id=#{id} AND reconcile_attempts=#{attempt} AND result_code='BALANCE_CHECKING' "
            + "AND status IN (4,5) AND is_delete=0")
    int finishEvidenceCheck(@Param("id") Long id, @Param("attempt") int attempt, @Param("status") int status,
                            @Param("code") String code, @Param("message") String message, @Param("ledger") Long ledger);

    /** A stale preparation request must never overwrite a committed debit claim. */
    @Update("UPDATE pay_order SET pay_channel_code=#{order.payChannelCode}, amount=#{order.amount}, "
            + "pay_type=#{order.payType}, pay_over_time=#{order.payOverTime}, qr_code_url='', status=1 "
            + "WHERE id=#{order.id} AND biz_user_id=#{order.bizUserId} AND status IN (0,1) AND is_delete=0")
    int resetPayOrderChannel(@Param("order") PayOrder order);
}
