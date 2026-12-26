package com.payment.system.infrastructure.configurations.guards;

import com.payment.system.domain.UnitTest;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class ProductionSafetyGuardTest extends UnitTest {

    @Test
    void givenMockedGatewayEnabled_whenStartingInProd_thenFailsToStart() {
        final var env = safeProdEnvironment().withProperty("fraud.mocked-gateway.enabled", "true");

        final var aException = Assertions.assertThrows(IllegalStateException.class,
                () -> new ProductionSafetyGuard(env).afterPropertiesSet());

        Assertions.assertTrue(aException.getMessage().contains("fraud.mocked-gateway.enabled"));
    }

    @Test
    void givenASafeConfiguration_whenStartingInProd_thenStarts() {
        Assertions.assertDoesNotThrow(() -> new ProductionSafetyGuard(safeProdEnvironment()).afterPropertiesSet());
    }

    private MockEnvironment safeProdEnvironment() {
        return new MockEnvironment()
                .withProperty("fraud.stats-repository-type", "redis")
                .withProperty("idempotency-key.storage.type", "redis")
                .withProperty("fraud.geo-location-provider", "maxmind")
                .withProperty("fraud.model-path", "/etc/app/fraud/model.tree")
                .withProperty("logging.level.com.payment.system", "INFO");
    }
}
