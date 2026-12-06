package com.payment.system.infrastructure.gateways.fraud;

import com.payment.system.application.gateways.FraudGateway;
import com.payment.system.domain.frauds.Verdict;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

public class MockedFraudGatewayImpl implements FraudGateway {

    private static final Logger log = LoggerFactory.getLogger(MockedFraudGatewayImpl.class);

    private final long baseLatencyMillis;
    private final double manualReviewRate;

    public MockedFraudGatewayImpl(
            long baseLatencyMillis,
            double manualReviewRate
    ) {
        log.warn("Using mocked fraud gateway with base latency {} ms and manual review rate {}. This should only be used for testing purposes.",
                baseLatencyMillis, manualReviewRate);
        this.baseLatencyMillis = baseLatencyMillis;
        this.manualReviewRate = manualReviewRate;
    }

    @Override
    public AssessmentResponse assess(final AttemptRequest attempt) {
        simulateLatency();
        return ThreadLocalRandom.current().nextDouble() < manualReviewRate
                ? new AssessmentResponse(Verdict.MANUAL_REVIEW, 0.7, List.of("MOCKED_MANUAL_REVIEW"), false)
                : new AssessmentResponse(Verdict.APPROVE, 0.1, List.of(), false);
    }

    private void simulateLatency() {
        if (baseLatencyMillis <= 0) {
            return;
        }
        try {
            long jitter = ThreadLocalRandom.current().nextLong(0, baseLatencyMillis + 1);
            Thread.sleep(baseLatencyMillis / 2 + jitter);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
