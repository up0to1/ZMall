package com.hmall.trade.service;

final class ReturnCaseWorkflow {
    enum State {
        PENDING_APPROVAL, AWAITING_WAYBILL, AWAITING_RECEIPT, PARTIALLY_RECEIVED, COMPLETED, CANCELLED, REJECTED, NEEDS_REVIEW
    }

    enum Actor {
        BUYER, MERCHANT, PLATFORM
    }

    enum Action {
        ACCEPT, REJECT, SUBMIT_WAYBILL, CANCEL
    }

    private ReturnCaseWorkflow() {
    }

    static State open(boolean hasReconciledPaymentEvidence) {
        return hasReconciledPaymentEvidence ? State.PENDING_APPROVAL : State.NEEDS_REVIEW;
    }

    static State resolve(State current, Actor actor, boolean resume, Long paymentLedgerId) {
        if (current != State.NEEDS_REVIEW || actor != Actor.PLATFORM
                || (resume ? paymentLedgerId == null || paymentLedgerId <= 0 : paymentLedgerId != null)) {
            throw new IllegalArgumentException("Invalid payment review");
        }
        return resume ? State.PENDING_APPROVAL : State.REJECTED;
    }

    static State change(State current, Actor actor, Action action) {
        if (actor == Actor.MERCHANT && current == State.PENDING_APPROVAL) {
            if (action == Action.ACCEPT) {
                return State.AWAITING_WAYBILL;
            }
            if (action == Action.REJECT) {
                return State.REJECTED;
            }
        }
        if (actor == Actor.BUYER) {
            if (action == Action.SUBMIT_WAYBILL && (current == State.AWAITING_WAYBILL || current == State.AWAITING_RECEIPT)) {
                return State.AWAITING_RECEIPT;
            }
            if (action == Action.CANCEL && (current == State.PENDING_APPROVAL || current == State.AWAITING_WAYBILL
                    || current == State.AWAITING_RECEIPT || current == State.NEEDS_REVIEW)) {
                return State.CANCELLED;
            }
        }
        throw new IllegalArgumentException("Return case does not allow this action");
    }

    static State receive(State current, Actor actor, long requested, long previouslyReceived, long received) {
        boolean consistent = current == State.AWAITING_RECEIPT && previouslyReceived == 0
                || current == State.PARTIALLY_RECEIVED && previouslyReceived > 0;
        if (actor != Actor.MERCHANT || !consistent || requested <= 0 || previouslyReceived < 0
                || previouslyReceived >= requested || received <= 0 || received > requested - previouslyReceived) {
            throw new IllegalArgumentException("Invalid physical return receipt");
        }
        return received == requested - previouslyReceived ? State.COMPLETED : State.PARTIALLY_RECEIVED;
    }
}
