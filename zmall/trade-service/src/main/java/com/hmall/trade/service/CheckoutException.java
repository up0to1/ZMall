package com.hmall.trade.service;

import com.hmall.common.exception.CommonException;

/** Safe public checkout outcome; never exposes downstream credentials or exception messages. */
public class CheckoutException extends CommonException {
    private final String errorCode;
    public CheckoutException(int status,String errorCode,String message) {
        super(message,status);this.errorCode=errorCode;
    }
    public String getErrorCode(){return errorCode;}
    static CheckoutException invalid(){return new CheckoutException(400,"CHECKOUT_INVALID","无效下单请求或请求键，请核对后提交");}
    static CheckoutException unconfirmed(){return new CheckoutException(503,"CHECKOUT_UNCONFIRMED","订单结果尚未确认，请保留原请求键并重试，不要重复创建");}
}
