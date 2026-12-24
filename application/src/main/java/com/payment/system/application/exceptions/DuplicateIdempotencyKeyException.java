package com.payment.system.application.exceptions;

import com.payment.system.domain.exceptions.NoStackTraceException;

public class DuplicateIdempotencyKeyException extends NoStackTraceException {

    public DuplicateIdempotencyKeyException(String idempotencyKey) {
        super("Idempotency key already exists: " + idempotencyKey, "DUPLICATE_IDEMPOTENCY_KEY");
    }
}
