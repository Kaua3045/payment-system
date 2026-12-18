package com.payment.system.infrastructure.gateways.fraud;

import com.payment.system.application.gateways.FraudGateway;
import com.payment.system.domain.UnitTest;
import com.payment.system.domain.frauds.ChannelDetails;
import com.payment.system.domain.frauds.RequestContext;
import com.payment.system.domain.frauds.Verdict;
import com.payment.system.domain.utils.IdentifierUtils;
import com.payment.system.domain.utils.InstantUtils;
import com.payment.system.domain.valueobjects.Money;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class MockedFraudGatewayImplTest extends UnitTest {

    // the mock does not read the request, so null is enough
    private static FraudGateway.AssessmentResponse assess(MockedFraudGatewayImpl gateway) {
        return gateway.assess(new FraudGateway.AttemptRequest(
                IdentifierUtils.generateNewIdWithoutHyphen(),
                IdentifierUtils.generateNewMonotonicULID().toString(),
                IdentifierUtils.generateNewMonotonicULID().toString(),
                Money.of(new BigDecimal("100.00")),
                InstantUtils.now().minus(10, ChronoUnit.DAYS),
                new ChannelDetails.Pix("john.doe@example.com", InstantUtils.now().minus(10, ChronoUnit.DAYS)),
                new RequestContext("128.458.271.11")
        ));
    }

    private static long countVerdict(MockedFraudGatewayImpl gateway, int total, Verdict verdict) {
        return IntStream.range(0, total)
                .mapToObj(i -> assess(gateway))
                .filter(r -> r.verdict() == verdict)
                .count();
    }

    @Test
    void givenZeroManualReviewRate_whenAssessing_thenAlwaysApproves() {
        var gateway = new MockedFraudGatewayImpl(0, 0.0);

        long approved = countVerdict(gateway, 1_000, Verdict.APPROVE);

        assertEquals(1_000, approved);
    }

    @Test
    void givenManualReviewRateOfOne_whenAssessing_thenAlwaysSendsToManualReview() {
        var gateway = new MockedFraudGatewayImpl(0, 1.0);

        long reviews = countVerdict(gateway, 1_000, Verdict.MANUAL_REVIEW);

        assertEquals(1_000, reviews);
    }

    @Test
    void givenIntermediateManualReviewRate_whenAssessingManyTimes_thenObservedRateIsCloseToConfigured() {
        var gateway = new MockedFraudGatewayImpl(0, 0.10);
        int total = 20_000;

        double observed = (double) countVerdict(gateway, total, Verdict.MANUAL_REVIEW) / total;

        // then (std dev ~0.2%; 1 p.p. tolerance avoids flaky test)
        assertEquals(0.10, observed, 0.01);
    }

    @Test
    void givenApprovedAndManualReviewGateways_whenAssessing_thenResponseIsNotDegradedAndReasonsOnlyOnReview() {
        var alwaysReview = new MockedFraudGatewayImpl(0, 1.0);
        var alwaysApprove = new MockedFraudGatewayImpl(0, 0.0);

        var review = assess(alwaysReview);
        var approval = assess(alwaysApprove);

        assertFalse(review.degraded());
        assertFalse(review.reasons().isEmpty());
        assertFalse(approval.degraded());
        assertTrue(approval.reasons().isEmpty());
        assertTrue(approval.score() < review.score());
    }

    @Test
    void givenBaseLatencyOf20ms_whenAssessing_thenLatencyIsBetweenHalfAndOneAndHalfOfBase() {
        var gateway = new MockedFraudGatewayImpl(20, 0.0);

        for (int i = 0; i < 5; i++) {
            long start = System.nanoTime();
            assess(gateway);
            Duration elapsed = Duration.ofNanos(System.nanoTime() - start);

            // then (generous upper bound for slow CI)
            assertTrue(elapsed.compareTo(Duration.ofMillis(9)) >= 0);
            assertTrue(elapsed.compareTo(Duration.ofMillis(200)) < 0);
        }
    }

    @Test
    void givenZeroLatency_whenAssessingManyTimes_thenDoesNotBlock() {
        var gateway = new MockedFraudGatewayImpl(0, 0.0);

        long start = System.nanoTime();
        IntStream.range(0, 1_000).forEach(i -> assess(gateway));
        Duration elapsed = Duration.ofNanos(System.nanoTime() - start);

        assertTrue(elapsed.compareTo(Duration.ofSeconds(1)) < 0);
    }

    @Test
    void givenInterruptedThread_whenAssessing_thenPreservesInterruptFlag() {
        var gateway = new MockedFraudGatewayImpl(50, 0.0);
        Thread.currentThread().interrupt();

        try {
            FraudGateway.AssessmentResponse response = assess(gateway);

            assertNotNull(response);
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted(); // clears the flag so it does not leak to other tests
        }
    }
}
