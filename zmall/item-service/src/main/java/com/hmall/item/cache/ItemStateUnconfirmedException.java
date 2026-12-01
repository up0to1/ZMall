package com.hmall.item.cache;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

public class ItemStateUnconfirmedException extends ResponseStatusException {
    public ItemStateUnconfirmedException() {
        super(HttpStatus.SERVICE_UNAVAILABLE,"ITEM_STATE_UNCONFIRMED: 状态待确认，请稍后重试");
    }
}
