package com.payment.system.infrastructure.idempotency.gateways;

import com.payment.system.application.wrapper.TracerWrapper;
import com.payment.system.infrastructure.idempotency.IdempotencyKeyDTO;
import com.payment.system.infrastructure.idempotency.IdempotencyKeyInput;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public class InMemoryIdempotencyKeyGateway implements IdempotencyKeyGateway {

    private static final Logger log = LoggerFactory.getLogger(InMemoryIdempotencyKeyGateway.class);
    private static final String IDEMPOTENCY_SPAN_NAME = "cache.idempotency_key";

    private final ConcurrentHashMap<String, Entry> idempotencyKeyMap;

    private final TracerWrapper tracerWrapper;

    public InMemoryIdempotencyKeyGateway(TracerWrapper tracerWrapper) {
        this.idempotencyKeyMap = new ConcurrentHashMap<>();
        this.tracerWrapper = tracerWrapper;
    }

    @Override
    public boolean tryAcquire(
            String idempotencyKey,
            String fingerprint,
            long lockTtlSeconds
    ) {
        return this.tracerWrapper.traceWithReturn(
                IDEMPOTENCY_SPAN_NAME.concat(".acquire_key"),
                span -> {
                    span.setAttribute("idempotency_key", idempotencyKey);
                    span.setAttribute("lock_ttl_seconds", lockTtlSeconds);
                    span.setAttribute("storage_type", "IN_MEMORY");

                    if (lockTtlSeconds <= 0) {
                        throw new IllegalArgumentException(
                                "Lock TTL must be greater than zero"
                        );
                    }

                    AtomicBoolean acquired = new AtomicBoolean(false);

                    long expiresAt = expirationTime(
                            lockTtlSeconds,
                            TimeUnit.SECONDS
                    );

                    this.idempotencyKeyMap.compute(idempotencyKey, (key, current) -> {
                        if (current == null || current.isExpired()) {
                            acquired.set(true);

                            log.debug("Acquiring idempotency key: {}", key);

                            return new Entry(
                                    new IdempotencyKeyDTO(
                                            0,
                                            "",
                                            Map.of(),
                                            IdempotencyKeyDTO.State.IN_PROGRESS,
                                            fingerprint
                                    ),
                                    expiresAt
                            );
                        }

                        return current;
                    });

                    if (acquired.get()) {
                        log.info("Idempotency key acquired: {}", idempotencyKey);
                    }

                    return acquired.get();
                }
        );
    }

    @Override
    public Optional<IdempotencyKeyDTO> find(String idempotencyKey) {
        return this.tracerWrapper.traceWithReturn(
                IDEMPOTENCY_SPAN_NAME.concat(".find_key"),
                span -> {
                    span.setAttribute("idempotency_key", idempotencyKey);
                    span.setAttribute("storage_type", "IN_MEMORY");

                    AtomicReference<IdempotencyKeyDTO> result =
                            new AtomicReference<>();

                    this.idempotencyKeyMap.computeIfPresent(
                            idempotencyKey,
                            (key, entry) -> {
                                if (entry.isExpired()) {
                                    log.debug(
                                            "Removing expired idempotency key: {}",
                                            key
                                    );
                                    return null;
                                }

                                result.set(entry.dto());
                                return entry;
                            }
                    );

                    return Optional.ofNullable(result.get());
                }
        );
    }

    @Override
    public void complete(
            String idempotencyKey,
            String fingerprint,
            IdempotencyKeyInput response,
            long ttl,
            TimeUnit timeUnit
    ) {
        this.tracerWrapper.trace(
                IDEMPOTENCY_SPAN_NAME.concat(".complete_key"),
                span -> {
                    span.setAttribute("idempotency_key", idempotencyKey);
                    span.setAttribute("lock_ttl_seconds", ttl);
                    span.setAttribute("storage_type", "IN_MEMORY");

                    if (ttl <= 0) {
                        throw new IllegalArgumentException(
                                "TTL must be greater than zero"
                        );
                    }

                    Objects.requireNonNull(response);
                    Objects.requireNonNull(timeUnit);

                    long expiresAt = expirationTime(ttl, timeUnit);

                    this.idempotencyKeyMap.computeIfPresent(
                            idempotencyKey,
                            (key, current) -> {
                                IdempotencyKeyDTO currentDTO = current.dto();

                                if (current.isExpired()
                                        || currentDTO.state()
                                        != IdempotencyKeyDTO.State.IN_PROGRESS
                                        || !Objects.equals(
                                        currentDTO.fingerprint(),
                                        fingerprint
                                )) {
                                    log.warn(
                                            "Could not complete idempotency key: {}",
                                            key
                                    );
                                    return current.isExpired() ? null : current;
                                }

                                log.debug(
                                        "Completing idempotency key: {}",
                                        key
                                );

                                return new Entry(
                                        new IdempotencyKeyDTO(
                                                response.statusCode(),
                                                response.body(),
                                                response.headers(),
                                                IdempotencyKeyDTO.State.COMPLETED,
                                                fingerprint
                                        ),
                                        expiresAt
                                );
                            }
                    );
                }
        );
    }

    @Override
    public void release(String idempotencyKey) {
        this.tracerWrapper.trace(
                IDEMPOTENCY_SPAN_NAME.concat(".release_key"),
                span -> {
                    span.setAttribute("idempotency_key", idempotencyKey);
                    span.setAttribute("storage_type", "IN_MEMORY");

                    this.idempotencyKeyMap.computeIfPresent(
                            idempotencyKey,
                            (key, current) -> {
                                if (current.isExpired()
                                        || current.dto().state()
                                        == IdempotencyKeyDTO.State.IN_PROGRESS) {
                                    log.debug(
                                            "Releasing idempotency key: {}",
                                            key
                                    );
                                    return null;
                                }

                                return current;
                            }
                    );
                }
        );
    }

    private long expirationTime(long ttl, TimeUnit timeUnit) {
        return System.nanoTime() + timeUnit.toNanos(ttl);
    }

    private record Entry(
            IdempotencyKeyDTO dto,
            long expiresAt
    ) {
        private boolean isExpired() {
            return System.nanoTime() - this.expiresAt >= 0;
        }
    }
}
