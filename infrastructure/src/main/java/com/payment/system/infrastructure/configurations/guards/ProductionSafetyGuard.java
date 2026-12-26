package com.payment.system.infrastructure.configurations.guards;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Objects;

@Component
@Profile({"production", "prod"})
public class ProductionSafetyGuard implements InitializingBean {

    private final Environment env;

    public ProductionSafetyGuard(final Environment env) {
        this.env = Objects.requireNonNull(env);
    }

    @Override
    public void afterPropertiesSet() {
        final var aProblems = new ArrayList<String>();

        if (env.getProperty("fraud.mocked-gateway.enabled", Boolean.class, false)) {
            aProblems.add("fraud.mocked-gateway.enabled must be false in production");
        }
        if (!"redis".equalsIgnoreCase(env.getProperty("fraud.stats-repository-type", ""))) {
            aProblems.add("fraud.stats-repository-type must be redis in production");
        }
        if (!"redis".equalsIgnoreCase(env.getProperty("idempotency-key.storage.type", ""))) {
            aProblems.add("idempotency-key.storage.type must be redis in production");
        }
        if ("static".equalsIgnoreCase(env.getProperty("fraud.geo-location-provider", ""))) {
            aProblems.add("fraud.geo-location-provider must not be static in production");
        }
        // TODO this needed attention
        if (env.getProperty("fraud.model-path", "").contains("dev-model")) {
            aProblems.add("fraud.model-path must not contain dev-model in production");
        }
        if ("DEBUG".equalsIgnoreCase(env.getProperty("logging.level.com.payment.system", ""))) {
            aProblems.add("logging.level.com.payment.system must not be DEBUG in production");
        }

        if (!aProblems.isEmpty()) {
            throw new IllegalStateException("Unsafe production configuration: " + String.join("; ", aProblems));
        }
    }
}
