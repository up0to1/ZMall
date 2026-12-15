package com.hmall.trade.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.hmall.common.exception.BadRequestException;
import com.hmall.trade.service.ReturnFreightService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/orders")
@RequiredArgsConstructor
public class ReturnFreightController {
    private static final String PATH = "/{orderId}/packages/{packageId}/returns/{caseId}/freight";
    private final ReturnFreightService freight;

    @GetMapping(PATH)
    public ResponseEntity<?> buyer(@PathVariable long orderId, @PathVariable long packageId, @PathVariable long caseId) {
        return ReturnCaseController.ok(freight.read(orderId, packageId, caseId, false));
    }

    @GetMapping("/merchant" + PATH)
    public ResponseEntity<?> store(@PathVariable long orderId, @PathVariable long packageId, @PathVariable long caseId) {
        return ReturnCaseController.ok(freight.read(orderId, packageId, caseId, true));
    }

    @PostMapping(PATH)
    public ResponseEntity<?> request(@PathVariable long orderId, @PathVariable long packageId, @PathVariable long caseId,
                                     @RequestBody JsonNode form) {
        validate(form);
        return ReturnCaseController.ok(freight.submit(orderId, packageId, caseId, form.get("version").longValue(),
                form.get("amountMinor").intValue(), null, null));
    }

    @PostMapping("/merchant" + PATH)
    public ResponseEntity<?> decide(@PathVariable long orderId, @PathVariable long packageId, @PathVariable long caseId,
                                    @RequestHeader(value="source-actor-id", required=false) Long actor,
                                    @RequestBody JsonNode form) {
        validate(form);
        if (!form.path("accept").isBoolean()) throw new BadRequestException("请明确确认或拒绝回寄运费");
        return ReturnCaseController.ok(freight.submit(orderId, packageId, caseId, form.get("version").longValue(),
                form.get("amountMinor").intValue(), form.get("accept").booleanValue(), actor));
    }

    static void validate(JsonNode form) {
        if (!form.path("amountMinor").isIntegralNumber() || !form.path("amountMinor").canConvertToInt()
                || form.path("amountMinor").intValue() <= 0 || !form.path("version").isIntegralNumber()
                || !form.path("version").canConvertToLong() || form.path("version").longValue() <= 0) {
            throw new BadRequestException("请核对申请版本和运费金额（分）");
        }
    }
}
