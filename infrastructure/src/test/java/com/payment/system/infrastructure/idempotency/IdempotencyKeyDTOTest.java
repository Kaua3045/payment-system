package com.payment.system.infrastructure.idempotency;

import com.payment.system.domain.UnitTest;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.Map;

class IdempotencyKeyDTOTest extends UnitTest {

    @Test
    void givenNullBodyAndHeaders_whenCreateDTO_thenUseDefaults() {
        IdempotencyKeyDTO dto = new IdempotencyKeyDTO(
                200,
                null,
                null,
                IdempotencyKeyDTO.State.COMPLETED,
                "fingerprint"
        );

        Assertions.assertEquals("", dto.body());
        Assertions.assertEquals(Map.of(), dto.headers());
    }

    @Test
    void givenNullStateAndZeroStatus_whenCreateDTO_thenUseInProgressState() {
        IdempotencyKeyDTO dto = new IdempotencyKeyDTO(
                0,
                "",
                Map.of(),
                null,
                "fingerprint"
        );

        Assertions.assertEquals(
                IdempotencyKeyDTO.State.IN_PROGRESS,
                dto.state()
        );
    }

    @Test
    void givenNullStateAndNonZeroStatus_whenCreateDTO_thenUseCompletedState() {
        IdempotencyKeyDTO dto = new IdempotencyKeyDTO(
                201,
                "{}",
                Map.of(),
                null,
                "fingerprint"
        );

        Assertions.assertEquals(
                IdempotencyKeyDTO.State.COMPLETED,
                dto.state()
        );
    }

    @Test
    void givenExplicitState_whenCreateDTO_thenPreserveState() {
        IdempotencyKeyDTO dto = new IdempotencyKeyDTO(
                0,
                null,
                null,
                IdempotencyKeyDTO.State.COMPLETED,
                "fingerprint"
        );

        Assertions.assertEquals(
                IdempotencyKeyDTO.State.COMPLETED,
                dto.state()
        );
    }
}
