package com.resilientpay.payment.domain.order;

/** Result of querying the payment gateway for the state of an order. */
public enum ObservationStatus {
    PAID,
    UNPAID,
    CLOSED,
    UNREACHABLE
}
