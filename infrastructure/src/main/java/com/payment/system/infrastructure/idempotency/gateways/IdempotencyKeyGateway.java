package com.payment.system.infrastructure.idempotency.gateways;

import com.payment.system.infrastructure.idempotency.IdempotencyKeyDTO;
import com.payment.system.infrastructure.idempotency.IdempotencyKeyInput;

import java.util.Optional;
import java.util.concurrent.TimeUnit;

public interface IdempotencyKeyGateway {

    boolean tryAcquire(String idempotencyKey, String fingerprint, long lockTtlSeconds);

    Optional<IdempotencyKeyDTO> find(String idempotencyKey);

    void complete(String idempotencyKey, String fingerprint, IdempotencyKeyInput response, long ttl, TimeUnit timeUnit);

    void release(String idempotencyKey);
}
