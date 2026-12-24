package com.payment.system.infrastructure.idempotency.gateways;

import com.payment.system.application.wrapper.TracerWrapper;
import com.payment.system.infrastructure.configurations.json.Json;
import com.payment.system.infrastructure.idempotency.IdempotencyKeyDTO;
import com.payment.system.infrastructure.idempotency.IdempotencyKeyInput;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.RedisTemplate;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

public class RedisIdempotencyKeyGateway implements IdempotencyKeyGateway {

    private static final String IDEMPOTENCY_KEY_PREFIX = "idempotency:";
    private static final String IDEMPOTENCY_SPAN_NAME = "cache.idempotency_key";

    private static final Logger log = LoggerFactory.getLogger(RedisIdempotencyKeyGateway.class);

    private final RedisTemplate<String, byte[]> redisTemplate;
    private final TracerWrapper tracerWrapper;

    public RedisIdempotencyKeyGateway(final RedisTemplate<String, byte[]> redisTemplate, TracerWrapper tracerWrapper) {
        this.redisTemplate = Objects.requireNonNull(redisTemplate);
        this.tracerWrapper = tracerWrapper;
    }

    @Override
    public boolean tryAcquire(String idempotencyKey, String fingerprint, long lockTtlSeconds) {
        return this.tracerWrapper.traceWithReturn(
                IDEMPOTENCY_SPAN_NAME.concat(".acquire_key"),
                (span) -> {
                    span.setAttribute("idempotency_key", idempotencyKey);
                    span.setAttribute("lock_ttl_seconds", lockTtlSeconds);
                    span.setAttribute("storage_type", "REDIS");

                    final var aMarker = new IdempotencyKeyDTO(
                            0, "", Map.of(), IdempotencyKeyDTO.State.IN_PROGRESS, fingerprint);

                    final var aSet = this.redisTemplate.opsForValue().setIfAbsent(
                            IDEMPOTENCY_KEY_PREFIX.concat(idempotencyKey),
                            Json.writeValueAsBytes(aMarker),
                            lockTtlSeconds,
                            TimeUnit.SECONDS
                    );

                    final var aAcquired = Boolean.TRUE.equals(aSet);
                    span.setAttribute("acquired", aAcquired);
                    log.debug("Idempotency key acquire [key:{}] [acquired:{}]", idempotencyKey, aAcquired);
                    return aAcquired;
                }
        );
    }

    @Override
    public Optional<IdempotencyKeyDTO> find(String idempotencyKey) {
        return this.tracerWrapper.traceWithReturn(
                IDEMPOTENCY_SPAN_NAME.concat(".find_key"),
                (span) -> {
                    span.setAttribute("idempotency_key", idempotencyKey);
                    span.setAttribute("storage_type", "REDIS");

                    final var aResult = this.redisTemplate.opsForValue()
                            .get(IDEMPOTENCY_KEY_PREFIX.concat(idempotencyKey));

                    if (aResult == null) {
                        return Optional.empty();
                    }

                    final var aDTO = Json.readValue(aResult, IdempotencyKeyDTO.class);
                    log.debug("Idempotency key found [key:{}] [state:{}]", idempotencyKey, aDTO.state());
                    return Optional.of(aDTO);
                }
        );
    }


    @Override
    public void complete(String idempotencyKey, String fingerprint, IdempotencyKeyInput response, long ttl, TimeUnit timeUnit) {
        this.tracerWrapper.trace(
                IDEMPOTENCY_SPAN_NAME.concat(".complete_key"),
                (span) -> {
                    span.setAttribute("idempotency_key", idempotencyKey);
                    span.setAttribute("ttl", ttl);
                    span.setAttribute("time_unit", timeUnit.name());
                    span.setAttribute("storage_type", "REDIS");

                    final var aDTO = new IdempotencyKeyDTO(
                            response.statusCode(),
                            response.body(),
                            response.headers(),
                            IdempotencyKeyDTO.State.COMPLETED,
                            fingerprint
                    );

                    this.redisTemplate.opsForValue().set(
                            IDEMPOTENCY_KEY_PREFIX.concat(idempotencyKey),
                            Json.writeValueAsBytes(aDTO),
                            ttl,
                            timeUnit
                    );

                    log.debug("Idempotency key completed [key:{}] [status:{}]", idempotencyKey, response.statusCode());
                }
        );
    }

    @Override
    public void release(String idempotencyKey) {
        this.tracerWrapper.trace(
                IDEMPOTENCY_SPAN_NAME.concat(".release_key"),
                (span) -> {
                    span.setAttribute("idempotency_key", idempotencyKey);
                    this.redisTemplate.delete(IDEMPOTENCY_KEY_PREFIX.concat(idempotencyKey));
                    log.debug("Idempotency key released [key:{}]", idempotencyKey);
                }
        );
    }
}
