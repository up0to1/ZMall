package com.hmall.item.inventory;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;

@ResponseStatus(HttpStatus.CONFLICT)
public class InventoryConflictException extends IllegalArgumentException {
    public InventoryConflictException(String message) { super(message); }
}
