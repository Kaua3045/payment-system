package com.payment.system.infrastructure.exceptions;

import com.payment.system.domain.exceptions.DomainException;

import java.util.List;

public class IdempotencyKeyReusedException extends DomainException {

    public IdempotencyKeyReusedException() {
        super("Idempotency key was already used with a different request", List.of(), "IDEMPOTENCY_KEY_REUSED");
    }
}
