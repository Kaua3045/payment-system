package com.payment.system.infrastructure.exceptions;

import com.payment.system.domain.exceptions.DomainException;

import java.util.List;

public class IdempotencyKeyInvalidException extends DomainException {

    public IdempotencyKeyInvalidException() {
        super("Idempotency key must be a valid UUID", List.of(), "INVALID_IDEMPOTENCY_KEY");
    }
}
