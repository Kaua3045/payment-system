package com.payment.system.infrastructure.idempotency;

import com.payment.system.AbstractCacheConfig;
import com.payment.system.IntegrationTest;
import com.payment.system.ObservationTest;
import com.payment.system.domain.utils.IdentifierUtils;
import com.payment.system.infrastructure.idempotency.gateways.IdempotencyKeyGateway;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;

import java.util.HashMap;
import java.util.Objects;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

@IntegrationTest
@TestPropertySource(properties = {
        "idempotency-key.storage.type=REDIS"
})
class RedisIdempotencyKeyGatewayTest extends AbstractCacheConfig implements ObservationTest {

//    private static final String IDEMPOTENCY_KEY_SAVE_WITH_BODY = "cache.idempotency_key.save_key_with_body";
//    private static final String IDEMPOTENCY_KEY_SAVE = "cache.idempotency_key.save_key";
//    private static final String IDEMPOTENCY_KEY_FIND = "cache.idempotency_key.find_key";

    private static final String IDEMPOTENCY_KEY_PREFIX = "idempotency:";

    private static final String IDEMPOTENCY_KEY_ACQUIRE =
            "cache.idempotency_key.acquire_key";

    private static final String IDEMPOTENCY_KEY_FIND =
            "cache.idempotency_key.find_key";

    private static final String IDEMPOTENCY_KEY_COMPLETE =
            "cache.idempotency_key.complete_key";

    private static final String IDEMPOTENCY_KEY_RELEASE =
            "cache.idempotency_key.release_key";

    @Autowired
    private RedisTemplate<String, Object> redisTemplate;

    @Autowired
    private IdempotencyKeyGateway idempotencyKeyGateway;

    @Autowired
    private InMemorySpanExporter spanExporter;

    @BeforeEach
    void cleanUp() {
        Objects.requireNonNull(redisTemplate.getConnectionFactory()).getConnection().serverCommands().flushAll();
        resetSpans();
    }

    @Test
    void givenANewIdempotencyKey_whenTryAcquire_thenShouldAcquire() {
        final var idempotencyKey = IdentifierUtils.generateNewIdWithoutHyphen();
        final var fingerprint = "fingerprint-123";

        final var result = idempotencyKeyGateway.tryAcquire(
                idempotencyKey,
                fingerprint,
                60
        );

        Assertions.assertTrue(result);

        final var storedKey = idempotencyKeyGateway.find(idempotencyKey);

        Assertions.assertTrue(storedKey.isPresent());
        Assertions.assertEquals(
                IdempotencyKeyDTO.State.IN_PROGRESS,
                storedKey.get().state()
        );
        Assertions.assertEquals(fingerprint, storedKey.get().fingerprint());

        assertSpanCreated(IDEMPOTENCY_KEY_ACQUIRE);
        assertSpanAttribute(IDEMPOTENCY_KEY_ACQUIRE, "idempotency_key", idempotencyKey);
        assertSpanAttribute(IDEMPOTENCY_KEY_ACQUIRE, "lock_ttl_seconds", 60L);
        assertSpanAttribute(IDEMPOTENCY_KEY_ACQUIRE, "storage_type", "REDIS");
        assertSpanAttribute(IDEMPOTENCY_KEY_ACQUIRE, "acquired", true);
    }

    @Test
    void givenAnExistingIdempotencyKey_whenTryAcquire_thenShouldNotAcquire() {
        final var idempotencyKey = IdentifierUtils.generateNewIdWithoutHyphen();

        Assertions.assertTrue(
                idempotencyKeyGateway.tryAcquire(
                        idempotencyKey,
                        "fingerprint-123",
                        60
                )
        );

        final var result = idempotencyKeyGateway.tryAcquire(
                idempotencyKey,
                "fingerprint-123",
                60
        );

        Assertions.assertFalse(result);

        assertSpanCreated(IDEMPOTENCY_KEY_ACQUIRE);
    }

    @Test
    void givenAnExistingIdempotencyKeyWithDifferentFingerprint_whenTryAcquire_thenShouldNotAcquire() {
        final var idempotencyKey = IdentifierUtils.generateNewIdWithoutHyphen();

        Assertions.assertTrue(
                idempotencyKeyGateway.tryAcquire(
                        idempotencyKey,
                        "fingerprint-123",
                        60
                )
        );

        final var result = idempotencyKeyGateway.tryAcquire(
                idempotencyKey,
                "fingerprint-456",
                60
        );

        Assertions.assertFalse(result);

        final var storedKey = idempotencyKeyGateway.find(idempotencyKey);

        Assertions.assertTrue(storedKey.isPresent());
        Assertions.assertEquals("fingerprint-123", storedKey.get().fingerprint());
    }

    @Test
    void givenANonExistingIdempotencyKey_whenFind_thenShouldReturnEmpty() {
        final var idempotencyKey = IdentifierUtils.generateNewIdWithoutHyphen();

        final var result = idempotencyKeyGateway.find(idempotencyKey);

        Assertions.assertTrue(result.isEmpty());

        assertSpanCreated(IDEMPOTENCY_KEY_FIND);
        assertSpanAttribute(IDEMPOTENCY_KEY_FIND, "idempotency_key", idempotencyKey);
        assertSpanAttribute(IDEMPOTENCY_KEY_FIND, "storage_type", "REDIS");
    }

    @Test
    void givenAnInProgressIdempotencyKey_whenFind_thenShouldReturnStoredData() {
        final var idempotencyKey = IdentifierUtils.generateNewIdWithoutHyphen();
        final var fingerprint = "fingerprint-123";

        idempotencyKeyGateway.tryAcquire(idempotencyKey, fingerprint, 60);

        final var result = idempotencyKeyGateway.find(idempotencyKey);

        Assertions.assertTrue(result.isPresent());
        Assertions.assertEquals(0, result.get().statusCode());
        Assertions.assertEquals("", result.get().body());
        Assertions.assertTrue(result.get().headers().isEmpty());
        Assertions.assertEquals(IdempotencyKeyDTO.State.IN_PROGRESS, result.get().state());
        Assertions.assertEquals(fingerprint, result.get().fingerprint());

        assertSpanCreated(IDEMPOTENCY_KEY_FIND);
    }

    @Test
    void givenAnInProgressIdempotencyKey_whenComplete_thenShouldStoreResponse() {
        final var idempotencyKey = IdentifierUtils.generateNewIdWithoutHyphen();
        final var fingerprint = "fingerprint-123";

        final var headers = new HashMap<String, String>();
        headers.put("location", "/transactions/123");
        headers.put("content-type", MediaType.APPLICATION_JSON_VALUE);

        final var responseBody = "{\"transactionId\":\"123\",\"status\":\"COMPLETED\"}";

        final var response = new IdempotencyKeyInput(
                201,
                responseBody,
                headers
        );

        idempotencyKeyGateway.tryAcquire(idempotencyKey, fingerprint, 60);

        idempotencyKeyGateway.complete(
                idempotencyKey,
                fingerprint,
                response,
                1,
                TimeUnit.HOURS
        );

        final var result = idempotencyKeyGateway.find(idempotencyKey);

        Assertions.assertTrue(result.isPresent());
        Assertions.assertEquals(201, result.get().statusCode());
        Assertions.assertEquals(responseBody, result.get().body());
        Assertions.assertEquals(headers, result.get().headers());
        Assertions.assertEquals(IdempotencyKeyDTO.State.COMPLETED, result.get().state());
        Assertions.assertEquals(fingerprint, result.get().fingerprint());

        assertSpanCreated(IDEMPOTENCY_KEY_COMPLETE);
        assertSpanAttribute(IDEMPOTENCY_KEY_COMPLETE, "idempotency_key", idempotencyKey);
        assertSpanAttribute(IDEMPOTENCY_KEY_COMPLETE, "ttl", 1L);
        assertSpanAttribute(IDEMPOTENCY_KEY_COMPLETE, "time_unit", TimeUnit.HOURS.name());
        assertSpanAttribute(IDEMPOTENCY_KEY_COMPLETE, "storage_type", "REDIS");
    }

    @Test
    void givenACompletedIdempotencyKey_whenTryAcquire_thenShouldNotAcquireAgain() {
        final var idempotencyKey = IdentifierUtils.generateNewIdWithoutHyphen();
        final var fingerprint = "fingerprint-123";

        idempotencyKeyGateway.tryAcquire(idempotencyKey, fingerprint, 60);

        idempotencyKeyGateway.complete(
                idempotencyKey,
                fingerprint,
                new IdempotencyKeyInput(
                        200,
                        "{\"result\":\"success\"}",
                        new HashMap<>()
                ),
                1,
                TimeUnit.HOURS
        );

        final var result = idempotencyKeyGateway.tryAcquire(
                idempotencyKey,
                fingerprint,
                60
        );

        Assertions.assertFalse(result);

        final var storedKey = idempotencyKeyGateway.find(idempotencyKey);

        Assertions.assertTrue(storedKey.isPresent());
        Assertions.assertEquals(
                IdempotencyKeyDTO.State.COMPLETED,
                storedKey.get().state()
        );
    }

    @Test
    void givenAnExistingIdempotencyKey_whenRelease_thenShouldDelete() {
        final var idempotencyKey = IdentifierUtils.generateNewIdWithoutHyphen();

        idempotencyKeyGateway.tryAcquire(
                idempotencyKey,
                "fingerprint-123",
                60
        );

        Assertions.assertTrue(idempotencyKeyGateway.find(idempotencyKey).isPresent());

        idempotencyKeyGateway.release(idempotencyKey);

        Assertions.assertTrue(idempotencyKeyGateway.find(idempotencyKey).isEmpty());

        assertSpanCreated(IDEMPOTENCY_KEY_RELEASE);
        assertSpanAttribute(IDEMPOTENCY_KEY_RELEASE, "idempotency_key", idempotencyKey);
    }

    @Test
    void givenAReleasedIdempotencyKey_whenTryAcquire_thenShouldAcquireAgain() {
        final var idempotencyKey = IdentifierUtils.generateNewIdWithoutHyphen();

        Assertions.assertTrue(
                idempotencyKeyGateway.tryAcquire(
                        idempotencyKey,
                        "fingerprint-123",
                        60
                )
        );

        idempotencyKeyGateway.release(idempotencyKey);

        Assertions.assertTrue(
                idempotencyKeyGateway.tryAcquire(
                        idempotencyKey,
                        "fingerprint-456",
                        60
                )
        );

        final var result = idempotencyKeyGateway.find(idempotencyKey);

        Assertions.assertTrue(result.isPresent());
        Assertions.assertEquals("fingerprint-456", result.get().fingerprint());
    }

    @Test
    void givenAValidIdempotencyKey_whenTryAcquire_thenShouldSetExpiration() {
        final var idempotencyKey = IdentifierUtils.generateNewIdWithoutHyphen();

        idempotencyKeyGateway.tryAcquire(
                idempotencyKey,
                "fingerprint-123",
                60
        );

        final var expiration = redisTemplate.getExpire(
                IDEMPOTENCY_KEY_PREFIX + idempotencyKey,
                TimeUnit.SECONDS
        );

        Assertions.assertNotNull(expiration);
        Assertions.assertTrue(expiration > 0);
        Assertions.assertTrue(expiration <= 60);
    }

    @Test
    void givenACompletedIdempotencyKey_whenComplete_thenShouldUpdateExpiration() {
        final var idempotencyKey = IdentifierUtils.generateNewIdWithoutHyphen();

        idempotencyKeyGateway.tryAcquire(
                idempotencyKey,
                "fingerprint-123",
                60
        );

        idempotencyKeyGateway.complete(
                idempotencyKey,
                "fingerprint-123",
                new IdempotencyKeyInput(
                        200,
                        "{\"result\":\"success\"}",
                        new HashMap<>()
                ),
                1,
                TimeUnit.HOURS
        );

        final var expiration = redisTemplate.getExpire(
                IDEMPOTENCY_KEY_PREFIX + idempotencyKey,
                TimeUnit.SECONDS
        );

        Assertions.assertNotNull(expiration);
        Assertions.assertTrue(expiration > 0);
        Assertions.assertTrue(expiration <= 3600);
    }


    @Test
    void givenConcurrentRequests_whenTryAcquire_thenOnlyOneShouldAcquire()
            throws InterruptedException {

        final var idempotencyKey =
                IdentifierUtils.generateNewIdWithoutHyphen();

        final int numberOfThreads = 10;

        final var acquiredCount = new AtomicInteger();
        final var ready = new CountDownLatch(numberOfThreads);
        final var start = new CountDownLatch(1);
        final var executor = Executors.newFixedThreadPool(numberOfThreads);

        try {
            final var futures = IntStream.range(0, numberOfThreads)
                    .mapToObj(i -> executor.submit(() -> {
                        ready.countDown();
                        start.await();

                        if (idempotencyKeyGateway.tryAcquire(
                                idempotencyKey,
                                "fingerprint-123",
                                60
                        )) {
                            acquiredCount.incrementAndGet();
                        }

                        return null;
                    }))
                    .toList();

            Assertions.assertTrue(
                    ready.await(5, TimeUnit.SECONDS),
                    "Threads did not become ready in time"
            );

            start.countDown();

            for (var future : futures) {
                future.get(5, TimeUnit.SECONDS);
            }

            Assertions.assertEquals(1, acquiredCount.get());

            final var result = idempotencyKeyGateway.find(idempotencyKey);

            Assertions.assertTrue(result.isPresent());

            Assertions.assertEquals(
                    IdempotencyKeyDTO.State.IN_PROGRESS,
                    result.orElseThrow().state()
            );
        } catch (ExecutionException | TimeoutException exception) {
            throw new AssertionError(exception.getCause());
        } finally {
            executor.shutdownNow();
        }
    }

    @Override
    public InMemorySpanExporter getSpanExporter() {
        return spanExporter;
    }
}
