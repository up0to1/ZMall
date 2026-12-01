package com.hmall.trade.controller;

import com.hmall.trade.service.CheckoutException;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import java.util.Map;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;

/** Scoped and ordered before the existing catch-all; all other exceptions retain their old handler. */
@Order(-100)
@RestControllerAdvice(assignableTypes=OrderController.class)
public class CheckoutExceptionAdvice {
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String,Object>> invalidBody(HttpMessageNotReadableException error) {
        return checkout(new CheckoutException(400,"CHECKOUT_INVALID","下单正文格式无效，请核对后提交"));
    }
    @ExceptionHandler(CheckoutException.class)
    public ResponseEntity<Map<String,Object>> checkout(CheckoutException error) {
        return ResponseEntity.status(error.getCode()).body(Map.of("code",error.getCode(),"errorCode",error.getErrorCode(),"msg",error.getMessage()));
    }
}
