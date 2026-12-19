package com.payment.system.infrastructure.exceptions;

import com.payment.system.domain.exceptions.DomainException;

import java.util.List;

public class IdempotencyKeyInProgressException extends DomainException {

    public IdempotencyKeyInProgressException() {
        super("A request with this idempotency key is still being processed", List.of(), "IDEMPOTENCY_KEY_IN_PROGRESS");
    }
}
