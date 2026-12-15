package com.hmall.trade.service;

import org.junit.jupiter.api.Test;

import static com.hmall.trade.service.ReturnCaseWorkflow.Action.ACCEPT;
import static com.hmall.trade.service.ReturnCaseWorkflow.Action.CANCEL;
import static com.hmall.trade.service.ReturnCaseWorkflow.Action.REJECT;
import static com.hmall.trade.service.ReturnCaseWorkflow.Action.SUBMIT_WAYBILL;
import static com.hmall.trade.service.ReturnCaseWorkflow.Actor.BUYER;
import static com.hmall.trade.service.ReturnCaseWorkflow.Actor.MERCHANT;
import static com.hmall.trade.service.ReturnCaseWorkflow.Actor.PLATFORM;
import static com.hmall.trade.service.ReturnCaseWorkflow.State.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ReturnCaseWorkflowTest {
    @Test
    void merchantApprovalDoesNotRecordAReceiptOrCompleteTheReturn() {
        assertEquals(PENDING_APPROVAL, ReturnCaseWorkflow.open(true));
        assertEquals(AWAITING_WAYBILL, ReturnCaseWorkflow.change(PENDING_APPROVAL, MERCHANT, ACCEPT));
        assertEquals(REJECTED, ReturnCaseWorkflow.change(PENDING_APPROVAL, MERCHANT, REJECT));
        assertThrows(IllegalArgumentException.class, () -> ReturnCaseWorkflow.receive(AWAITING_WAYBILL, MERCHANT, 2, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> ReturnCaseWorkflow.change(PENDING_APPROVAL, BUYER, ACCEPT));
    }

    @Test
    void buyerCanReplaceTheWaybillOrCancelOnlyBeforeFirstReceipt() {
        assertEquals(AWAITING_RECEIPT, ReturnCaseWorkflow.change(AWAITING_WAYBILL, BUYER, SUBMIT_WAYBILL));
        assertEquals(AWAITING_RECEIPT, ReturnCaseWorkflow.change(AWAITING_RECEIPT, BUYER, SUBMIT_WAYBILL));
        assertEquals(CANCELLED, ReturnCaseWorkflow.change(AWAITING_RECEIPT, BUYER, CANCEL));
        assertThrows(IllegalArgumentException.class, () -> ReturnCaseWorkflow.change(PARTIALLY_RECEIVED, BUYER, SUBMIT_WAYBILL));
        assertThrows(IllegalArgumentException.class, () -> ReturnCaseWorkflow.change(PARTIALLY_RECEIVED, BUYER, CANCEL));
        assertThrows(IllegalArgumentException.class, () -> ReturnCaseWorkflow.change(AWAITING_WAYBILL, MERCHANT, SUBMIT_WAYBILL));
    }

    @Test
    void incrementalMerchantReceiptsKeepTheCaseOpenUntilItsRequestedUnitsAreComplete() {
        assertEquals(PARTIALLY_RECEIVED, ReturnCaseWorkflow.receive(AWAITING_RECEIPT, MERCHANT, 3, 0, 1));
        assertEquals(COMPLETED, ReturnCaseWorkflow.receive(PARTIALLY_RECEIVED, MERCHANT, 3, 1, 2));
        assertThrows(IllegalArgumentException.class, () -> ReturnCaseWorkflow.receive(AWAITING_RECEIPT, BUYER, 3, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> ReturnCaseWorkflow.receive(AWAITING_RECEIPT, PLATFORM, 3, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> ReturnCaseWorkflow.receive(PARTIALLY_RECEIVED, MERCHANT, 3, 1, 3));
        assertThrows(IllegalArgumentException.class, () -> ReturnCaseWorkflow.receive(COMPLETED, MERCHANT, 3, 3, 1));
    }

    @Test
    void missingPaymentEvidenceCannotEnterAutomaticReceiptOrRefundFlow() {
        assertEquals(NEEDS_REVIEW, ReturnCaseWorkflow.open(false));
        assertEquals(PENDING_APPROVAL, ReturnCaseWorkflow.resolve(NEEDS_REVIEW, PLATFORM, true, 64L));
        assertEquals(REJECTED, ReturnCaseWorkflow.resolve(NEEDS_REVIEW, PLATFORM, false, null));
        assertThrows(IllegalArgumentException.class, () -> ReturnCaseWorkflow.resolve(NEEDS_REVIEW, PLATFORM, true, null));
        assertThrows(IllegalArgumentException.class, () -> ReturnCaseWorkflow.resolve(NEEDS_REVIEW, MERCHANT, true, 64L));
        assertThrows(IllegalArgumentException.class, () -> ReturnCaseWorkflow.resolve(CANCELLED, PLATFORM, true, 64L));
        assertEquals(CANCELLED, ReturnCaseWorkflow.change(NEEDS_REVIEW, BUYER, CANCEL));
        assertThrows(IllegalArgumentException.class, () -> ReturnCaseWorkflow.change(NEEDS_REVIEW, MERCHANT, ACCEPT));
        assertThrows(IllegalArgumentException.class, () -> ReturnCaseWorkflow.receive(NEEDS_REVIEW, MERCHANT, 1, 0, 1));
    }
}
