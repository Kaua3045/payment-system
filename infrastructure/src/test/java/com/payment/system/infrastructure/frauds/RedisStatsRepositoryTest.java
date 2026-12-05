package com.payment.system.infrastructure.frauds;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.payment.system.AbstractCacheConfig;
import com.payment.system.IntegrationTest;
import com.payment.system.application.repositories.StatsRepository;
import com.payment.system.domain.frauds.*;
import com.payment.system.domain.utils.IdentifierUtils;
import com.payment.system.domain.utils.InstantUtils;
import com.payment.system.domain.valueobjects.Money;
import com.payment.system.infrastructure.frauds.stats.RedisStatsRepository;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.test.context.TestPropertySource;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

@IntegrationTest
@TestPropertySource(properties = {
        "fraud.stats-repository-type=REDIS"
})
class RedisStatsRepositoryTest extends AbstractCacheConfig {

    private static final String ORIGIN = "01ORIGIN";
    private static final String PAYEE = "01PAYEE";
    private static final GeoPoint SAO_PAULO = new GeoPoint(-23.55, -46.63, "BR");
    private static final GeoPoint MANAUS = new GeoPoint(-3.11, -60.02, "BR");

    @Autowired
    @Qualifier("statsRedisTemplate")
    private RedisTemplate<String, String> redis;

    @Autowired
    private StatsRepository repository;

    private Instant now;

    @BeforeEach
    void cleanUp() {
        Objects.requireNonNull(redis.getConnectionFactory()).getConnection().serverCommands().flushAll();

        now = InstantUtils.now().truncatedTo(ChronoUnit.MILLIS);
    }

    @Test
    void givenOriginWithoutHistory_whenLoad_thenShouldReturnEmptyStats() {
        final var stats = repository.load(attempt(newId(), ORIGIN, PAYEE, "5.00", now, null));

        Assertions.assertEquals(0, stats.count1m());
        Assertions.assertEquals(0, stats.count1h());
        Assertions.assertEquals(0, stats.count24h());
        assertMoney("0.00", stats.sum1h());
        assertMoney("0.00", stats.sum24h());
        Assertions.assertEquals(0, stats.distinctPayees24h());
        assertMoney("0.00", stats.avgAmount());
        Assertions.assertFalse(stats.knowPayee());
        Assertions.assertNull(stats.lastSeen());
    }

    @Test
    void givenOriginWithoutHistory_whenLoad_thenShouldNotCreateAnyKey() {
        repository.load(attempt(newId(), ORIGIN, PAYEE, "5.00", now, null));

        Assertions.assertFalse(redis.hasKey(key(ORIGIN, "events")));
        Assertions.assertFalse(redis.hasKey(key(ORIGIN, "data")));
        Assertions.assertFalse(redis.hasKey(key(ORIGIN, "payees")));
        Assertions.assertFalse(redis.hasKey(key(ORIGIN, "profile")));
    }

    @Test
    void givenAnApprovedAttempt_whenRecordAndLoad_thenShouldLearnEverything() {
        repository.record(attempt(newId(), ORIGIN, PAYEE, "100.00", now.minusSeconds(10), SAO_PAULO),
                assessment(Verdict.APPROVE));

        final var stats = repository.load(attempt(newId(), ORIGIN, PAYEE, "5.00", now, null));

        Assertions.assertEquals(1, stats.count1m());
        Assertions.assertEquals(1, stats.count1h());
        Assertions.assertEquals(1, stats.count24h());
        assertMoney("100.00", stats.sum1h());
        assertMoney("100.00", stats.sum24h());
        Assertions.assertEquals(1, stats.distinctPayees24h());
        assertMoney("100.00", stats.avgAmount());
        Assertions.assertTrue(stats.knowPayee());
        Assertions.assertNotNull(stats.lastSeen());
        Assertions.assertEquals(SAO_PAULO, stats.lastSeen().point());
        Assertions.assertEquals(now.minusSeconds(10), stats.lastSeen().at());
    }

    @Test
    void givenAnApprovedAttempt_whenRecord_thenShouldCreateAllKeysWithCorrectContent() {
        final var id = newId();
        repository.record(attempt(id, ORIGIN, PAYEE, "5.00", now, SAO_PAULO), assessment(Verdict.APPROVE));

        Assertions.assertEquals(1L, zcard(ORIGIN));
        Assertions.assertEquals(now.toEpochMilli(),
                Objects.requireNonNull(redis.opsForZSet().score(key(ORIGIN, "events"), id)).longValue());
        Assertions.assertEquals("5.00|" + PAYEE, redis.opsForHash().get(key(ORIGIN, "data"), id));
        Assertions.assertEquals(Boolean.TRUE, redis.opsForSet().isMember(key(ORIGIN, "payees"), PAYEE));
        Assertions.assertEquals("1", redis.opsForHash().get(key(ORIGIN, "profile"), "count"));
        Assertions.assertEquals("500", redis.opsForHash().get(key(ORIGIN, "profile"), "sumCents"));
        Assertions.assertNotNull(redis.opsForHash().get(key(ORIGIN, "profile"), "loc"));
        Assertions.assertEquals(String.valueOf(now.toEpochMilli()),
                redis.opsForHash().get(key(ORIGIN, "profile"), "locAt"));
    }

    @ParameterizedTest
    @EnumSource(value = Verdict.class, mode = EnumSource.Mode.EXCLUDE, names = "APPROVE")
    void givenANonApprovedAttempt_whenRecord_thenShouldCountForVelocityButNotLearn(final Verdict verdict) {
        repository.record(attempt(newId(), ORIGIN, PAYEE, "100.00", now.minusSeconds(5), SAO_PAULO),
                assessment(verdict));

        final var stats = repository.load(attempt(newId(), ORIGIN, PAYEE, "5.00", now, null));

        Assertions.assertEquals(1, stats.count1m());
        Assertions.assertEquals(1, stats.count24h());
        assertMoney("100.00", stats.sum24h());
        Assertions.assertEquals(1, stats.distinctPayees24h());
        Assertions.assertFalse(stats.knowPayee());
        assertMoney("0.00", stats.avgAmount());
        Assertions.assertNull(stats.lastSeen());
    }

    @ParameterizedTest
    @EnumSource(value = Verdict.class, mode = EnumSource.Mode.EXCLUDE, names = "APPROVE")
    void givenANonApprovedAttempt_whenRecord_thenShouldNotCreatePayeesNorProfileKeys(final Verdict verdict) {
        repository.record(attempt(newId(), ORIGIN, PAYEE, "100.00", now, SAO_PAULO), assessment(verdict));

        Assertions.assertTrue(redis.hasKey(key(ORIGIN, "events")));
        Assertions.assertTrue(redis.hasKey(key(ORIGIN, "data")));
        Assertions.assertFalse(redis.hasKey(key(ORIGIN, "payees")));
        Assertions.assertFalse(redis.hasKey(key(ORIGIN, "profile")));
    }

    @Test
    void givenSameAttemptIdRecordedTwice_whenLoad_thenShouldCountOnlyOnce() {
        final var id = newId();
        repository.record(attempt(id, ORIGIN, PAYEE, "10.00", now, SAO_PAULO), assessment(Verdict.APPROVE));
        repository.record(attempt(id, ORIGIN, PAYEE, "10.00", now, SAO_PAULO), assessment(Verdict.APPROVE));

        final var stats = repository.load(attempt(newId(), ORIGIN, PAYEE, "5.00", now, null));

        Assertions.assertEquals(1, stats.count24h());
        assertMoney("10.00", stats.sum24h());
        assertMoney("10.00", stats.avgAmount());
        Assertions.assertEquals("1", redis.opsForHash().get(key(ORIGIN, "profile"), "count"));
        Assertions.assertEquals("1000", redis.opsForHash().get(key(ORIGIN, "profile"), "sumCents"));
    }

    @Test
    void givenDeniedThenApprovedWithSameId_whenRecord_thenFirstWinsAndNothingIsLearned() {
        final var id = newId();
        repository.record(attempt(id, ORIGIN, PAYEE, "10.00", now, SAO_PAULO), assessment(Verdict.MANUAL_REVIEW));
        repository.record(attempt(id, ORIGIN, PAYEE, "10.00", now, SAO_PAULO), assessment(Verdict.APPROVE));

        final var stats = repository.load(attempt(newId(), ORIGIN, PAYEE, "5.00", now, null));

        Assertions.assertEquals(1, stats.count24h());
        Assertions.assertFalse(stats.knowPayee());
        assertMoney("0.00", stats.avgAmount());
    }

    @Test
    void givenAttemptWithSameIdOfRecordedEvent_whenLoad_thenShouldIgnoreItself() {
        final var id = newId();
        final var recorded = attempt(id, ORIGIN, PAYEE, "10.00", now, null);
        repository.record(recorded, assessment(Verdict.APPROVE));

        final var stats = repository.load(attempt(id, ORIGIN, PAYEE, "10.00", now, null));

        Assertions.assertEquals(0, stats.count1m());
        Assertions.assertEquals(0, stats.count1h());
        Assertions.assertEquals(0, stats.count24h());
        assertMoney("0.00", stats.sum24h());
        Assertions.assertEquals(0, stats.distinctPayees24h());
        Assertions.assertTrue(stats.knowPayee());
    }

    @Test
    void givenLoadCalledTwice_whenNoRecordBetween_thenShouldReturnSameStatsAndNotMutate() {
        repository.record(attempt(newId(), ORIGIN, PAYEE, "10.00", now.minusSeconds(30), SAO_PAULO),
                assessment(Verdict.APPROVE));
        final var probe = attempt(newId(), ORIGIN, PAYEE, "5.00", now, null);

        final var first = repository.load(probe);
        final var second = repository.load(probe);

        Assertions.assertEquals(first, second);
        Assertions.assertEquals(1L, zcard(ORIGIN));
    }

    @Test
    void givenEventsAtDifferentAges_whenLoad_thenShouldBucketByWindow() {
        record(now.minusSeconds(30), "1.00");            // 1m, 1h, 24h
        record(now.minus(Duration.ofMinutes(30)), "2.00"); // 1h, 24h
        record(now.minus(Duration.ofHours(10)), "4.00");   // 24h

        final var stats = repository.load(attempt(newId(), ORIGIN, PAYEE, "5.00", now, null));

        Assertions.assertEquals(1, stats.count1m());
        Assertions.assertEquals(2, stats.count1h());
        Assertions.assertEquals(3, stats.count24h());
        assertMoney("3.00", stats.sum1h());
        assertMoney("7.00", stats.sum24h());
    }

    @Test
    void givenEventExactlyOneMinuteOld_whenLoad_thenShouldCountInOneMinuteWindow() {
        record(now.minus(Duration.ofMinutes(1)), "1.00");

        final var stats = repository.load(attempt(newId(), ORIGIN, PAYEE, "5.00", now, null));

        Assertions.assertEquals(1, stats.count1m());
        Assertions.assertEquals(1, stats.count1h());
    }

    @Test
    void givenEventOneMinuteAndOneMilliOld_whenLoad_thenShouldNotCountInOneMinuteWindow() {
        record(now.minus(Duration.ofMinutes(1)).minusMillis(1), "1.00");

        final var stats = repository.load(attempt(newId(), ORIGIN, PAYEE, "5.00", now, null));

        Assertions.assertEquals(0, stats.count1m());
        Assertions.assertEquals(1, stats.count1h());
        Assertions.assertEquals(1, stats.count24h());
    }

    @Test
    void givenEventExactlyOneHourOld_whenLoad_thenShouldCountInOneHourWindow() {
        record(now.minus(Duration.ofHours(1)), "3.00");

        final var stats = repository.load(attempt(newId(), ORIGIN, PAYEE, "5.00", now, null));

        Assertions.assertEquals(1, stats.count1h());
        assertMoney("3.00", stats.sum1h());
    }

    @Test
    void givenEventOneHourAndOneMilliOld_whenLoad_thenShouldNotCountInOneHourWindow() {
        record(now.minus(Duration.ofHours(1)).minusMillis(1), "3.00");

        final var stats = repository.load(attempt(newId(), ORIGIN, PAYEE, "5.00", now, null));

        Assertions.assertEquals(0, stats.count1h());
        assertMoney("0.00", stats.sum1h());
        Assertions.assertEquals(1, stats.count24h());
        assertMoney("3.00", stats.sum24h());
    }

    @Test
    void givenEventExactly24hOld_whenLoad_thenShouldStillCount() {
        record(now.minus(Duration.ofHours(24)), "3.00");

        final var stats = repository.load(attempt(newId(), ORIGIN, PAYEE, "5.00", now, null));

        Assertions.assertEquals(1, stats.count24h());
        assertMoney("3.00", stats.sum24h());
    }

    @Test
    void givenEvent24hAndOneMilliOld_whenLoad_thenShouldDropAndRemoveFromRedis() {
        record(now.minus(Duration.ofHours(24)).minusMillis(1), "3.00");

        final var stats = repository.load(attempt(newId(), ORIGIN, PAYEE, "5.00", now, null));

        Assertions.assertEquals(0, stats.count24h());
        Assertions.assertEquals(0L, zcard(ORIGIN));
        Assertions.assertEquals(0L, redis.opsForHash().size(key(ORIGIN, "data")));
    }

    @Test
    void givenExpiredEventsButRecentOnes_whenLoad_thenShouldRemoveOnlyExpired() {
        record(now.minus(Duration.ofHours(30)), "9.00");
        record(now.minus(Duration.ofMinutes(5)), "1.00");

        final var stats = repository.load(attempt(newId(), ORIGIN, PAYEE, "5.00", now, null));

        Assertions.assertEquals(1, stats.count24h());
        assertMoney("1.00", stats.sum24h());
        Assertions.assertEquals(1L, zcard(ORIGIN));
        Assertions.assertEquals(1L, redis.opsForHash().size(key(ORIGIN, "data")));
    }

    @Test
    void givenOldEvent_whenRecordNewerAttempt_thenShouldTrimOldWithoutLoad() {
        record(now.minus(Duration.ofHours(30)), "9.00");
        record(now, "1.00");

        Assertions.assertEquals(1L, zcard(ORIGIN));
        Assertions.assertEquals(1L, redis.opsForHash().size(key(ORIGIN, "data")));
    }

    @Test
    void givenMoreExpiredEventsThanTheTrimBatchSize_whenLoad_thenShouldRemoveAll() {
        final var events = key(ORIGIN, "events");
        final var data = key(ORIGIN, "data");
        final var oldScore = now.minus(Duration.ofHours(30)).toEpochMilli();
        for (int i = 0; i < 1_200; i++) {
            redis.opsForZSet().add(events, "old-" + i, oldScore);
            redis.opsForHash().put(data, "old-" + i, "1.00|" + PAYEE);
        }

        final var stats = repository.load(attempt(newId(), ORIGIN, PAYEE, "5.00", now, null));

        Assertions.assertEquals(0, stats.count24h());
        Assertions.assertEquals(0L, zcard(ORIGIN));
        Assertions.assertEquals(0L, redis.opsForHash().size(data));
    }

    @Test
    void givenEventsToSamePayee_whenLoad_thenDistinctPayeesCountsOnce() {
        record(now.minusSeconds(10), "1.00", PAYEE);
        record(now.minusSeconds(20), "1.00", PAYEE);

        final var stats = repository.load(attempt(newId(), ORIGIN, PAYEE, "5.00", now, null));

        Assertions.assertEquals(2, stats.count24h());
        Assertions.assertEquals(1, stats.distinctPayees24h());
    }

    @Test
    void givenEventsToDifferentPayees_whenLoad_thenDistinctPayeesCountsEach() {
        record(now.minusSeconds(10), "1.00", "payee-a");
        record(now.minusSeconds(20), "1.00", "payee-b");
        record(now.minusSeconds(30), "1.00", "payee-c");

        final var stats = repository.load(attempt(newId(), ORIGIN, "payee-a", "5.00", now, null));

        Assertions.assertEquals(3, stats.distinctPayees24h());
    }

    @Test
    void givenApprovedToPayeeA_whenLoadForPayeeB_thenKnowPayeeIsFalse() {
        record(now.minusSeconds(10), "1.00", "payee-a");

        final var forA = repository.load(attempt(newId(), ORIGIN, "payee-a", "5.00", now, null));
        final var forB = repository.load(attempt(newId(), ORIGIN, "payee-b", "5.00", now, null));

        Assertions.assertTrue(forA.knowPayee());
        Assertions.assertFalse(forB.knowPayee());
    }

    @Test
    void givenKnownPayeeWhoseEventsExpired_whenLoad_thenStillKnownButNotCountedAsDistinct() {
        record(now.minus(Duration.ofHours(30)), "1.00", "payee-a");

        final var stats = repository.load(attempt(newId(), ORIGIN, "payee-a", "5.00", now, null));

        Assertions.assertTrue(stats.knowPayee());
        Assertions.assertEquals(0, stats.distinctPayees24h());
        Assertions.assertEquals(0, stats.count24h());
    }

    @Test
    void givenPayeeContainingPipe_whenRecordAndLoad_thenShouldParseCorrectly() {
        final var payee = "bank|branch|123";
        record(now.minusSeconds(10), "7.50", payee);

        final var stats = repository.load(attempt(newId(), ORIGIN, payee, "5.00", now, null));

        Assertions.assertTrue(stats.knowPayee());
        Assertions.assertEquals(1, stats.distinctPayees24h());
        assertMoney("7.50", stats.sum24h());
    }

    @Test
    void givenApprovedAttempts_whenLoad_thenAverageUsesOnlyApproved() {
        record(now.minusSeconds(10), "10.00");
        record(now.minusSeconds(20), "20.00");
        repository.record(attempt(newId(), ORIGIN, PAYEE, "1000.00", now.minusSeconds(30), null),
                assessment(Verdict.MANUAL_REVIEW));

        final var stats = repository.load(attempt(newId(), ORIGIN, PAYEE, "5.00", now, null));

        Assertions.assertEquals(3, stats.count24h());
        assertMoney("15.00", stats.avgAmount());
    }

    @Test
    void givenAverageNeedingRounding_whenLoad_thenShouldUseHalfEven() {
        record(now.minusSeconds(10), "10.00");
        record(now.minusSeconds(20), "5.01"); // 15.01 / 2 = 7.505 -> HALF_EVEN = 7.50

        final var stats = repository.load(attempt(newId(), ORIGIN, PAYEE, "5.00", now, null));

        assertMoney("7.50", stats.avgAmount());
    }

    @Test
    void givenAverageRepeatingDecimal_whenLoad_thenShouldRoundToTwoPlaces() {
        record(now.minusSeconds(10), "10.00");
        record(now.minusSeconds(20), "5.00");
        record(now.minusSeconds(30), "5.00"); // 20 / 3 = 6.666... -> 6.67

        final var stats = repository.load(attempt(newId(), ORIGIN, PAYEE, "5.00", now, null));

        assertMoney("6.67", stats.avgAmount());
    }

    @Test
    void givenManySmallAmounts_whenRecord_thenShouldNotLosePrecision() {
        for (int i = 0; i < 30; i++) {
            record(now.minusSeconds(i + 1), "0.01");
        }

        final var stats = repository.load(attempt(newId(), ORIGIN, PAYEE, "5.00", now, null));

        assertMoney("0.30", stats.sum24h());
        assertMoney("0.01", stats.avgAmount());
        Assertions.assertEquals("30", redis.opsForHash().get(key(ORIGIN, "profile"), "sumCents"));
    }

    @Test
    void givenLargeAmount_whenRecord_thenShouldStoreCentsWithoutOverflow() {
        record(now.minusSeconds(10), "99999999999.99");

        final var stats = repository.load(attempt(newId(), ORIGIN, PAYEE, "5.00", now, null));

        assertMoney("99999999999.99", stats.sum24h());
        assertMoney("99999999999.99", stats.avgAmount());
        Assertions.assertEquals("9999999999999", redis.opsForHash().get(key(ORIGIN, "profile"), "sumCents"));
    }

    @Test
    void givenSuccessiveApprovedAttempts_whenRecord_thenLastSeenFollowsTheLatestApproved() {
        repository.record(attempt(newId(), ORIGIN, PAYEE, "1.00", now.minusSeconds(60), SAO_PAULO),
                assessment(Verdict.APPROVE));
        repository.record(attempt(newId(), ORIGIN, PAYEE, "1.00", now.minusSeconds(30), MANAUS),
                assessment(Verdict.APPROVE));

        final var stats = repository.load(attempt(newId(), ORIGIN, PAYEE, "5.00", now, null));

        Assertions.assertEquals(MANAUS, stats.lastSeen().point());
        Assertions.assertEquals(now.minusSeconds(30), stats.lastSeen().at());
    }

    @Test
    void givenSuspiciousAttemptFromAnotherLocation_whenRecord_thenLastTrustedLocationIsKept() {
        repository.record(attempt(newId(), ORIGIN, PAYEE, "1.00", now.minusSeconds(60), SAO_PAULO),
                assessment(Verdict.APPROVE));
        repository.record(attempt(newId(), ORIGIN, PAYEE, "1.00", now.minusSeconds(30), MANAUS),
                assessment(Verdict.MANUAL_REVIEW));

        final var stats = repository.load(attempt(newId(), ORIGIN, PAYEE, "5.00", now, null));

        Assertions.assertEquals(SAO_PAULO, stats.lastSeen().point());
        Assertions.assertEquals(now.minusSeconds(60), stats.lastSeen().at());
    }

    @Test
    void givenApprovedAttemptWithoutLocation_whenRecord_thenShouldKeepPreviousLastSeen() {
        repository.record(attempt(newId(), ORIGIN, PAYEE, "1.00", now.minusSeconds(60), SAO_PAULO),
                assessment(Verdict.APPROVE));
        repository.record(attempt(newId(), ORIGIN, PAYEE, "1.00", now.minusSeconds(30), null),
                assessment(Verdict.APPROVE));

        final var stats = repository.load(attempt(newId(), ORIGIN, PAYEE, "5.00", now, null));

        Assertions.assertEquals(SAO_PAULO, stats.lastSeen().point());
        Assertions.assertEquals(now.minusSeconds(60), stats.lastSeen().at());
        Assertions.assertEquals(2, stats.count24h());
    }

    @Test
    void givenApprovedAttemptsWithoutAnyLocation_whenLoad_thenLastSeenIsNull() {
        record(now.minusSeconds(10), "1.00");

        final var stats = repository.load(attempt(newId(), ORIGIN, PAYEE, "5.00", now, null));

        Assertions.assertNull(stats.lastSeen());
        Assertions.assertTrue(stats.knowPayee());
    }

    @Test
    void givenCorruptedLocationInRedis_whenLoad_thenShouldReturnNullLastSeenWithoutFailing() {
        repository.record(attempt(newId(), ORIGIN, PAYEE, "1.00", now.minusSeconds(10), SAO_PAULO),
                assessment(Verdict.APPROVE));
        redis.opsForHash().put(key(ORIGIN, "profile"), "loc", "not-a-json");

        final var stats = Assertions.assertDoesNotThrow(
                () -> repository.load(attempt(newId(), ORIGIN, PAYEE, "5.00", now, null)));

        Assertions.assertNull(stats.lastSeen());
        Assertions.assertTrue(stats.knowPayee());
        Assertions.assertEquals(1, stats.count24h());
    }

    @Test
    void givenEventWithoutDataInRedis_whenLoad_thenShouldSkipItWithoutFailing() {
        final var id = newId();
        repository.record(attempt(id, ORIGIN, PAYEE, "10.00", now.minusSeconds(10), null),
                assessment(Verdict.APPROVE));
        redis.opsForHash().delete(key(ORIGIN, "data"), id);

        final var stats = Assertions.assertDoesNotThrow(
                () -> repository.load(attempt(newId(), ORIGIN, PAYEE, "5.00", now, null)));

        Assertions.assertEquals(0, stats.count24h());
        assertMoney("0.00", stats.sum24h());
    }

    @Test
    void givenDifferentOrigins_whenRecordAndLoad_thenStatsAreIsolated() {
        repository.record(attempt(newId(), "origin-a", PAYEE, "10.00", now.minusSeconds(10), SAO_PAULO),
                assessment(Verdict.APPROVE));
        repository.record(attempt(newId(), "origin-b", "other-payee", "99.00", now.minusSeconds(10), MANAUS),
                assessment(Verdict.APPROVE));

        final var a = repository.load(attempt(newId(), "origin-a", PAYEE, "5.00", now, null));
        final var b = repository.load(attempt(newId(), "origin-b", PAYEE, "5.00", now, null));

        Assertions.assertEquals(1, a.count24h());
        assertMoney("10.00", a.sum24h());
        Assertions.assertTrue(a.knowPayee());
        Assertions.assertEquals(SAO_PAULO, a.lastSeen().point());

        Assertions.assertEquals(1, b.count24h());
        assertMoney("99.00", b.sum24h());
        Assertions.assertFalse(b.knowPayee());
        Assertions.assertEquals(MANAUS, b.lastSeen().point());
    }

    @Test
    void givenSameAttemptIdInDifferentOrigins_whenRecord_thenBothAreRecorded() {
        final var id = newId();
        repository.record(attempt(id, "origin-a", PAYEE, "10.00", now, null), assessment(Verdict.APPROVE));
        repository.record(attempt(id, "origin-b", PAYEE, "10.00", now, null), assessment(Verdict.APPROVE));

        Assertions.assertEquals(1L, zcard("origin-a"));
        Assertions.assertEquals(1L, zcard("origin-b"));
    }

    @Test
    void givenApprovedAttempt_whenRecord_thenShouldSetTtlOnAllKeys() {
        record(now, "1.00");

        assertTtl("events", RedisStatsRepository.EVENTS_TTL, key(ORIGIN, "events"));
        assertTtl("data", RedisStatsRepository.EVENTS_TTL, key(ORIGIN, "data"));
        assertTtl("payees", RedisStatsRepository.PROFILE_TTL, key(ORIGIN, "payees"));
        assertTtl("profile", RedisStatsRepository.PROFILE_TTL, key(ORIGIN, "profile"));
    }

    @Test
    void givenNonApprovedAttempt_whenRecord_thenEventsAndDataHaveTtl() {
        repository.record(attempt(newId(), ORIGIN, PAYEE, "1.00", now, null), assessment(Verdict.MANUAL_REVIEW));

        Assertions.assertTrue(redis.getExpire(key(ORIGIN, "events"), TimeUnit.MILLISECONDS) > 0);
        Assertions.assertTrue(redis.getExpire(key(ORIGIN, "data"), TimeUnit.MILLISECONDS) > 0);
    }

    @Test
    void givenConcurrentDistinctAttempts_whenRecord_thenShouldNotLoseAnyUpdate() throws Exception {
        final int threads = 20;
        final var attempts = new ArrayList<Attempt>();
        for (int i = 0; i < threads; i++) {
            attempts.add(attempt(newId(), ORIGIN, PAYEE, "5.00", now.minusSeconds(i + 1), SAO_PAULO));
        }
        final var approve = assessment(Verdict.APPROVE);

        runConcurrently(attempts, a -> repository.record(a, approve));

        final var stats = repository.load(attempt(newId(), ORIGIN, PAYEE, "5.00", now, null));

        Assertions.assertEquals(threads, stats.count24h());
        assertMoney("100.00", stats.sum24h());
        assertMoney("5.00", stats.avgAmount());
        Assertions.assertEquals(String.valueOf(threads), redis.opsForHash().get(key(ORIGIN, "profile"), "count"));
        Assertions.assertEquals("10000", redis.opsForHash().get(key(ORIGIN, "profile"), "sumCents"));
        Assertions.assertEquals((long) threads, zcard(ORIGIN));
    }

    @Test
    void givenConcurrentSameAttemptId_whenRecord_thenShouldRecordExactlyOnce() throws Exception {
        final int threads = 20;
        final var id = newId();
        final var attempts = new ArrayList<Attempt>();
        for (int i = 0; i < threads; i++) {
            attempts.add(attempt(id, ORIGIN, PAYEE, "5.00", now, SAO_PAULO));
        }
        final var approve = assessment(Verdict.APPROVE);

        runConcurrently(attempts, a -> repository.record(a, approve));

        Assertions.assertEquals(1L, zcard(ORIGIN));
        Assertions.assertEquals("1", redis.opsForHash().get(key(ORIGIN, "profile"), "count"));
        Assertions.assertEquals("500", redis.opsForHash().get(key(ORIGIN, "profile"), "sumCents"));
    }

    @Test
    void givenConcurrentLoadsAndRecords_whenExecuting_thenShouldNeverFail() throws Exception {
        final int threads = 30;
        final var attempts = new ArrayList<Attempt>();
        for (int i = 0; i < threads; i++) {
            attempts.add(attempt(newId(), ORIGIN, PAYEE, "1.00", now.minusSeconds(i + 1), SAO_PAULO));
        }
        final var approve = assessment(Verdict.APPROVE);

        runConcurrently(attempts, a -> {
            repository.load(a);
            repository.record(a, approve);
            repository.load(a);
        });

        final var stats = repository.load(attempt(newId(), ORIGIN, PAYEE, "5.00", now, null));
        Assertions.assertEquals(threads, stats.count24h());
        assertMoney("30.00", stats.sum24h());
    }

    @Test
    void givenRedisReturnsNull_whenLoad_thenShouldReturnEmptyStats() {
        @SuppressWarnings("unchecked") final RedisTemplate<String, String> nullTemplate = Mockito.mock(RedisTemplate.class); // execute() return null
        final var repo = new RedisStatsRepository(nullTemplate, new ObjectMapper());

        final var stats = repo.load(attempt(newId(), ORIGIN, PAYEE, "5.00", now, null));

        Assertions.assertEquals(Stats.empty(), stats);
    }

    @ParameterizedTest
    @CsvSource({"1,true", "0,false"})
    void givenKnownPayeeFlagReturnedAsString_whenLoad_thenShouldParseIt(final String raw, final boolean expected) {
        @SuppressWarnings("unchecked") final RedisTemplate<String, String> template = Mockito.mock(RedisTemplate.class);
        final List<Object> response = List.of(
                List.of(),                                   // events
                List.of(),                                   // data
                Arrays.asList((Object) null, null, null, null), // profile empty
                raw                                          // SISMEMBER as String, not Long
        );
        Mockito.doReturn(response).when(template).execute(
                ArgumentMatchers.any(RedisScript.class),
                ArgumentMatchers.anyList(),
                ArgumentMatchers.any(Object[].class));
        final var repo = new RedisStatsRepository(template, new ObjectMapper());

        final var stats = repo.load(attempt(newId(), ORIGIN, PAYEE, "5.00", now, null));

        Assertions.assertEquals(expected, stats.knowPayee());
    }

    @Test
    void givenLocationSerializationFails_whenRecord_thenShouldRecordEverythingExceptLocation() throws Exception {
        final var failingMapper = Mockito.mock(ObjectMapper.class);
        Mockito.when(failingMapper.writeValueAsString(Mockito.any()))
                .thenThrow(new JsonProcessingException("boom") {
                });
        final var repo = new RedisStatsRepository(redis, failingMapper);

        Assertions.assertDoesNotThrow(() ->
                repo.record(attempt(newId(), ORIGIN, PAYEE, "5.00", now, SAO_PAULO), assessment(Verdict.APPROVE)));

        Assertions.assertEquals(1L, zcard(ORIGIN));
        Assertions.assertEquals("1", redis.opsForHash().get(key(ORIGIN, "profile"), "count"));
        Assertions.assertEquals("500", redis.opsForHash().get(key(ORIGIN, "profile"), "sumCents"));
        Assertions.assertEquals(Boolean.TRUE, redis.opsForSet().isMember(key(ORIGIN, "payees"), PAYEE));
        Assertions.assertNull(redis.opsForHash().get(key(ORIGIN, "profile"), "loc"));
        Assertions.assertNull(redis.opsForHash().get(key(ORIGIN, "profile"), "locAt"));

        final var stats = repository.load(attempt(newId(), ORIGIN, PAYEE, "5.00", now, null));
        Assertions.assertNull(stats.lastSeen());
        Assertions.assertTrue(stats.knowPayee());
    }

    @Test
    void givenProfileWithLocationButWithoutTimestamp_whenLoad_thenLastSeenIsNull() throws Exception {
        record(now.minusSeconds(10), "1.00");
        redis.opsForHash().put(key(ORIGIN, "profile"), "loc", new ObjectMapper().writeValueAsString(SAO_PAULO));

        final var stats = repository.load(attempt(newId(), ORIGIN, PAYEE, "5.00", now, null));

        Assertions.assertNull(stats.lastSeen());
        Assertions.assertTrue(stats.knowPayee());
    }

    @Test
    void givenProfileWithTimestampButWithoutLocation_whenLoad_thenLastSeenIsNull() {
        record(now.minusSeconds(10), "1.00");
        redis.opsForHash().put(key(ORIGIN, "profile"), "locAt", String.valueOf(now.toEpochMilli()));

        final var stats = repository.load(attempt(newId(), ORIGIN, PAYEE, "5.00", now, null));

        Assertions.assertNull(stats.lastSeen());
        Assertions.assertTrue(stats.knowPayee());
    }

    @Test
    void givenProfileWithCountButWithoutSum_whenLoad_thenAverageIsZeroAndDoesNotFail() {
        redis.opsForHash().put(key(ORIGIN, "profile"), "count", "2");

        final var stats = Assertions.assertDoesNotThrow(
                () -> repository.load(attempt(newId(), ORIGIN, PAYEE, "5.00", now, null)));

        assertMoney("0.00", stats.avgAmount());
    }

    @Test
    void givenRedisReturnsAnEmptyList_whenLoad_thenShouldReturnEmptyStats() {
        @SuppressWarnings("unchecked")
        final RedisTemplate<String, String> template = Mockito.mock(RedisTemplate.class);
        Mockito.doReturn(List.of()).when(template).execute(
                ArgumentMatchers.any(RedisScript.class),
                ArgumentMatchers.anyList(),
                ArgumentMatchers.any(Object[].class));
        final var repo = new RedisStatsRepository(template, new ObjectMapper());

        final var stats = Assertions.assertDoesNotThrow(
                () -> repo.load(attempt(newId(), ORIGIN, PAYEE, "5.00", now, null)));

        Assertions.assertEquals(Stats.empty(), stats);
    }

    // Helpers

    private void record(final Instant at, final String amount) {
        record(at, amount, PAYEE);
    }

    private void record(final Instant at, final String amount, final String payee) {
        repository.record(attempt(newId(), ORIGIN, payee, amount, at, null), assessment(Verdict.APPROVE));
    }

    private Attempt attempt(
            final String id,
            final String origin,
            final String destination,
            final String amount,
            final Instant at,
            final GeoPoint location
    ) {
        final var attempt = Mockito.mock(Attempt.class);
        Mockito.when(attempt.id()).thenReturn(id);
        Mockito.when(attempt.origin()).thenReturn(origin);
        Mockito.when(attempt.destination()).thenReturn(destination);
        Mockito.when(attempt.amount()).thenReturn(Money.of(new BigDecimal(amount)));
        Mockito.when(attempt.at()).thenReturn(at);
        Mockito.when(attempt.location()).thenReturn(location);
        return attempt;
    }

    private Assessment assessment(final Verdict verdict) {
        final var assessment = Mockito.mock(Assessment.class);
        Mockito.when(assessment.verdict()).thenReturn(verdict);
        return assessment;
    }

    private String newId() {
        return IdentifierUtils.generateNewIdWithoutHyphen();
    }

    private static String key(final String origin, final String suffix) {
        return "fraud:stats:{" + origin + "}:" + suffix;
    }

    private long zcard(final String origin) {
        return Objects.requireNonNullElse(redis.opsForZSet().zCard(key(origin, "events")), 0L);
    }

    private static void assertMoney(final String expected, final Money actual) {
        Assertions.assertNotNull(actual);
        Assertions.assertEquals(0, new BigDecimal(expected).compareTo(actual.amount()),
                "expected " + expected + " but was " + actual.amount());
    }

    private void assertTtl(final String name, final Duration expected, final String key) {
        final var actual = redis.getExpire(key, TimeUnit.MILLISECONDS);
        Assertions.assertTrue(
                actual > expected.toMillis() - 5_000 && actual <= expected.toMillis(),
                name + " ttl=" + actual + "ms, expected ~" + expected.toMillis() + "ms"
        );
    }

    private void runConcurrently(final List<Attempt> attempts, final java.util.function.Consumer<Attempt> action)
            throws Exception {
        final var pool = Executors.newFixedThreadPool(attempts.size());
        final var ready = new CountDownLatch(attempts.size());
        final var start = new CountDownLatch(1);
        try {
            final List<Future<?>> futures = new ArrayList<>();
            for (final var attempt : attempts) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        start.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    action.accept(attempt);
                }));
            }
            Assertions.assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            for (final var future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
