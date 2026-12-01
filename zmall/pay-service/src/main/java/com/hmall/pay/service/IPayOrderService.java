package com.hmall.pay.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.hmall.pay.domain.dto.PayApplyDTO;
import com.hmall.pay.domain.dto.PayOrderFormDTO;
import com.hmall.pay.domain.po.PayOrder;

import java.util.List;


/**
 * <p>
 * 支付订单 服务类
 * </p>
 *
 * @author 虎哥
 * @since 2023-05-16
 */
public interface IPayOrderService extends IService<PayOrder> {

    void reconcileDueBalances();

    String applyPayOrder(PayApplyDTO applyDTO);

    void tryPayOrderByBalance(PayOrderFormDTO payOrderFormDTO);

    List<PayOrder> queryPayOrdersForCurrentUser();

    PayOrder queryPayOrderForCurrentUser(Long bizOrderNo);

    PayOrder queryByBizOrderNo(Long bizOrderNo);

    int closeForOrderTimeout(long orderId, long userId, int amount);
}
