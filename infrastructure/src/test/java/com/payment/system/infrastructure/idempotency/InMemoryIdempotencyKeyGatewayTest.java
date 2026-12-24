package com.payment.system.infrastructure.idempotency;

import com.payment.system.IntegrationTest;
import com.payment.system.infrastructure.idempotency.gateways.IdempotencyKeyGateway;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@IntegrationTest
public class InMemoryIdempotencyKeyGatewayTest {

    @Autowired
    private IdempotencyKeyGateway gateway;

    @Test
    void givenAnExpiredKey_whenComplete_thenRemoveKey() throws InterruptedException {
        String key = newKey();

        Assertions.assertTrue(
                gateway.tryAcquire(key, "fingerprint", 1)
        );

        TimeUnit.MILLISECONDS.sleep(1100);

        gateway.complete(
                key,
                "fingerprint",
                new IdempotencyKeyInput(200, "OK", Map.of()),
                1,
                TimeUnit.HOURS
        );

        Assertions.assertTrue(gateway.find(key).isEmpty());
    }

    @Test
    void givenACompletedKey_whenCompleteAgain_thenKeepOriginalResponse() {
        String key = newKey();

        gateway.tryAcquire(key, "fingerprint", 60);

        gateway.complete(
                key,
                "fingerprint",
                new IdempotencyKeyInput(201, "Original", Map.of()),
                1,
                TimeUnit.HOURS
        );

        gateway.complete(
                key,
                "fingerprint",
                new IdempotencyKeyInput(200, "Updated", Map.of()),
                1,
                TimeUnit.HOURS
        );

        IdempotencyKeyDTO result = gateway.find(key).orElseThrow();

        Assertions.assertEquals(201, result.statusCode());
        Assertions.assertEquals("Original", result.body());
        Assertions.assertEquals(
                IdempotencyKeyDTO.State.COMPLETED,
                result.state()
        );
    }

    @Test
    void givenAnExpiredKey_whenRelease_thenRemoveKey() throws InterruptedException {
        String key = newKey();

        Assertions.assertTrue(
                gateway.tryAcquire(key, "fingerprint", 1)
        );

        TimeUnit.MILLISECONDS.sleep(1100);

        gateway.release(key);

        Assertions.assertTrue(gateway.find(key).isEmpty());
    }

    @Test
    void givenAValidKey_whenTryAcquire_thenAcquireKey() {
        String key = newKey();

        boolean acquired = gateway.tryAcquire(key, "fingerprint", 60);

        Assertions.assertTrue(acquired);

        IdempotencyKeyDTO result = gateway.find(key).orElseThrow();

        Assertions.assertEquals(
                IdempotencyKeyDTO.State.IN_PROGRESS,
                result.state()
        );
        Assertions.assertEquals("fingerprint", result.fingerprint());
    }

    @Test
    void givenAnAcquiredKey_whenTryAcquireAgain_thenDoNotAcquireKey() {
        String key = newKey();

        Assertions.assertTrue(gateway.tryAcquire(key, "fingerprint", 60));

        Assertions.assertFalse(
                gateway.tryAcquire(key, "fingerprint", 60)
        );
    }

    @Test
    void givenAnExistingKey_whenFind_thenReturnKey() {
        String key = newKey();

        gateway.tryAcquire(key, "fingerprint", 60);

        Assertions.assertTrue(gateway.find(key).isPresent());
    }

    @Test
    void givenAnInvalidKey_whenFind_thenReturnEmpty() {
        Assertions.assertTrue(
                gateway.find(newKey()).isEmpty()
        );
    }

    @Test
    void givenAnAcquiredKey_whenComplete_thenSaveResponse() {
        String key = newKey();

        IdempotencyKeyInput response = new IdempotencyKeyInput(
                201,
                "{\"id\":\"123\"}",
                Map.of("Location", "/api/accounts/123")
        );

        Assertions.assertTrue(
                gateway.tryAcquire(key, "fingerprint", 60)
        );

        Assertions.assertDoesNotThrow(
                () -> gateway.complete(
                        key,
                        "fingerprint",
                        response,
                        1,
                        TimeUnit.HOURS
                )
        );

        IdempotencyKeyDTO result = gateway.find(key).orElseThrow();

        Assertions.assertEquals(
                IdempotencyKeyDTO.State.COMPLETED,
                result.state()
        );
        Assertions.assertEquals(201, result.statusCode());
        Assertions.assertEquals("{\"id\":\"123\"}", result.body());
        Assertions.assertEquals(
                "/api/accounts/123",
                result.headers().get("Location")
        );
        Assertions.assertEquals("fingerprint", result.fingerprint());
    }

    @Test
    void givenAnAcquiredKeyWithDifferentFingerprint_whenComplete_thenKeepInProgress() {
        String key = newKey();

        gateway.tryAcquire(key, "original-fingerprint", 60);

        IdempotencyKeyInput response = new IdempotencyKeyInput(
                200,
                "OK",
                Map.of()
        );

        gateway.complete(
                key,
                "different-fingerprint",
                response,
                1,
                TimeUnit.HOURS
        );

        IdempotencyKeyDTO result = gateway.find(key).orElseThrow();

        Assertions.assertEquals(
                IdempotencyKeyDTO.State.IN_PROGRESS,
                result.state()
        );
        Assertions.assertEquals(
                "original-fingerprint",
                result.fingerprint()
        );
    }

    @Test
    void givenACompletedKey_whenRelease_thenKeepCompletedKey() {
        String key = newKey();

        gateway.tryAcquire(key, "fingerprint", 60);

        gateway.complete(
                key,
                "fingerprint",
                new IdempotencyKeyInput(200, "OK", Map.of()),
                1,
                TimeUnit.HOURS
        );

        gateway.release(key);

        IdempotencyKeyDTO result = gateway.find(key).orElseThrow();

        Assertions.assertEquals(
                IdempotencyKeyDTO.State.COMPLETED,
                result.state()
        );
    }

    @Test
    void givenAnAcquiredKey_whenRelease_thenRemoveKey() {
        String key = newKey();

        gateway.tryAcquire(key, "fingerprint", 60);

        gateway.release(key);

        Assertions.assertTrue(gateway.find(key).isEmpty());
    }

    @Test
    void givenAReleasedKey_whenTryAcquireAgain_thenAcquireKey() {
        String key = newKey();

        Assertions.assertTrue(
                gateway.tryAcquire(key, "fingerprint", 60)
        );

        gateway.release(key);

        Assertions.assertTrue(
                gateway.tryAcquire(key, "fingerprint", 60)
        );
    }

    @Test
    void givenACompletedKeyWithExpiredTtl_whenFind_thenReturnEmpty() throws InterruptedException {
        String key = newKey();

        gateway.tryAcquire(key, "fingerprint", 60);

        gateway.complete(
                key,
                "fingerprint",
                new IdempotencyKeyInput(200, "OK", Map.of()),
                30,
                TimeUnit.MILLISECONDS
        );

        TimeUnit.MILLISECONDS.sleep(60);

        Assertions.assertTrue(gateway.find(key).isEmpty());
    }

    @Test
    void givenACompletedKeyWithExpiredTtl_whenTryAcquire_thenAcquireAgain() throws InterruptedException {
        String key = newKey();

        gateway.tryAcquire(key, "fingerprint", 60);

        gateway.complete(
                key,
                "fingerprint",
                new IdempotencyKeyInput(200, "OK", Map.of()),
                30,
                TimeUnit.MILLISECONDS
        );

        TimeUnit.MILLISECONDS.sleep(60);

        Assertions.assertTrue(
                gateway.tryAcquire(key, "new-fingerprint", 60)
        );

        IdempotencyKeyDTO result = gateway.find(key).orElseThrow();

        Assertions.assertEquals(
                IdempotencyKeyDTO.State.IN_PROGRESS,
                result.state()
        );
        Assertions.assertEquals("new-fingerprint", result.fingerprint());
    }

    @Test
    void givenAnInvalidTtl_whenTryAcquire_thenThrowException() {
        Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> gateway.tryAcquire(newKey(), "fingerprint", 0)
        );
    }

    @Test
    void givenAnInvalidTtl_whenComplete_thenThrowException() {
        String key = newKey();

        gateway.tryAcquire(key, "fingerprint", 60);

        Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> gateway.complete(
                        key,
                        "fingerprint",
                        new IdempotencyKeyInput(200, "OK", Map.of()),
                        0,
                        TimeUnit.SECONDS
                )
        );
    }

    private String newKey() {
        return UUID.randomUUID().toString();
    }
}