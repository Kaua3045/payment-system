package com.payment.system.infrastructure.frauds.stats;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.payment.system.application.repositories.StatsRepository;
import com.payment.system.domain.frauds.*;
import com.payment.system.domain.valueobjects.Money;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

public class RedisStatsRepository implements StatsRepository {

    private static final Logger log = LoggerFactory.getLogger(RedisStatsRepository.class);

    // TODO this this durations in future if needed, receive them from configuration or environment variables
    public static final Duration WINDOW = Duration.ofHours(24);
    public static final Duration EVENTS_TTL = Duration.ofHours(25); // Set TTL slightly longer than the window
    public static final Duration PROFILE_TTL = Duration.ofDays(7); // Profile approved count and sum should be kept for a longer period

    // Remove events outside the window (ZSET + HASH of data) in batches, to avoid exceeding the unpack limit.
    private static final String TRIM = """
            local cursorKey = KEYS[1]
            while true do
              local old = redis.call('ZRANGEBYSCORE', KEYS[1], '-inf', '(' .. cutoff, 'LIMIT', 0, 500)
              if #old == 0 then break end
              redis.call('ZREM', KEYS[1], unpack(old))
              redis.call('HDEL', KEYS[2], unpack(old))
            end
            """;

    // KEYS: 1 events(zset), 2 data(hash), 3 payees(set), 4 profile(hash)
    // ARGV: 1 cutoffMillis, 2 destination
    private static final DefaultRedisScript<List> LOAD = new DefaultRedisScript<>("""
            local cutoff = tonumber(ARGV[1])
            """ + TRIM + """
            return {
              redis.call('ZRANGEBYSCORE', KEYS[1], cutoff, '+inf', 'WITHSCORES'),
              redis.call('HGETALL', KEYS[2]),
              redis.call('HMGET', KEYS[4], 'count', 'sumCents', 'loc', 'locAt'),
              redis.call('SISMEMBER', KEYS[3], ARGV[2])
            }
            """, List.class);

    // ARGV: 1 cutoff, 2 id, 3 atMillis, 4 amount, 5 payee, 6 approved(0/1), 7 cents, 8 locJson|'', 9 eventsTtlMs, 10 profileTtlMs
    private static final DefaultRedisScript<Long> RECORD = new DefaultRedisScript<>("""
            local cutoff = tonumber(ARGV[1])
            if redis.call('ZSCORE', KEYS[1], ARGV[2]) then return 0 end
            """ + TRIM + """
            redis.call('ZADD', KEYS[1], ARGV[3], ARGV[2])
            redis.call('HSET', KEYS[2], ARGV[2], ARGV[4] .. '|' .. ARGV[5])
            redis.call('PEXPIRE', KEYS[1], ARGV[9])
            redis.call('PEXPIRE', KEYS[2], ARGV[9])
            if ARGV[6] == '1' then
              redis.call('SADD', KEYS[3], ARGV[5])
              redis.call('HINCRBY', KEYS[4], 'count', 1)
              redis.call('HINCRBY', KEYS[4], 'sumCents', ARGV[7])
              if ARGV[8] ~= '' then
                redis.call('HSET', KEYS[4], 'loc', ARGV[8], 'locAt', ARGV[3])
              end
              redis.call('PEXPIRE', KEYS[3], ARGV[10])
              redis.call('PEXPIRE', KEYS[4], ARGV[10])
            end
            return 1
            """, Long.class);

    private final RedisTemplate<String, String> redisTemplate;
    private final ObjectMapper mapper;

    public RedisStatsRepository(final RedisTemplate<String, String> redisTemplate, final ObjectMapper mapper) {
        this.redisTemplate = Objects.requireNonNull(redisTemplate);
        this.mapper = Objects.requireNonNull(mapper);
    }

    private static List<String> keys(final String origin) {
        final var base = "fraud:stats:{" + origin + "}:";
        return List.of(base + "events", base + "data", base + "payees", base + "profile");
    }

    @Override
    public Stats load(final Attempt attempt) {
        final long start = System.nanoTime();
        log.debug("RedisStatsRepository loading stats origin={} attemptId={}", attempt.origin(), attempt.id());

        final Instant now = attempt.at();
        final long cutoff = now.minus(WINDOW).toEpochMilli();

        final List<Object> result = this.redisTemplate.execute(LOAD, keys(attempt.origin()),
                String.valueOf(cutoff), attempt.destination());

        if (result == null || result.size() < 4) {
            log.warn("RedisStatsRepository load returned unexpected result={} for origin={} attemptId={}",
                    result, attempt.origin(), attempt.id());
            // TODO consider throwing an exception instead of failing open (see decision 0013)
            return Stats.empty();
        }

        final List<Object> zset = (List<Object>) result.get(0); // id, score, id, score...
        final List<Object> hash = (List<Object>) result.get(1);   // id, "amount|payee", ...
        final List<Object> prof = (List<Object>) result.get(2);   // count, sumCents, loc, locAt
        final boolean knownPayee = toLong(result.get(3)) == 1L;

        final Map<String, String> data = new HashMap<>();
        for (int i = 0; i + 1 < hash.size(); i += 2) {
            data.put((String) hash.get(i), (String) hash.get(i + 1));
        }

        int count1m = 0, count1h = 0, count24h = 0;
        BigDecimal sum1h = BigDecimal.ZERO, sum24h = BigDecimal.ZERO;
        final Set<String> payees = new HashSet<>();

        for (int i = 0; i + 1 < zset.size(); i += 2) {
            final String id = (String) zset.get(i);
            if (id.equals(attempt.id())) continue;

            final String raw = data.get(id);
            if (raw == null) {
                log.warn("RedisStatsRepository event {} without data (origin={}), skipping", id, attempt.origin());
                continue;
            }
            final int sep = raw.indexOf('|');
            final BigDecimal amount = new BigDecimal(raw.substring(0, sep));
            final String payee = raw.substring(sep + 1);

            final Instant at = Instant.ofEpochMilli((long) Double.parseDouble((String) zset.get(i + 1)));
            final Duration age = Duration.between(at, now);

            count24h++;
            sum24h = sum24h.add(amount);
            payees.add(payee);

            if (age.compareTo(Duration.ofHours(1)) <= 0) {
                count1h++;
                sum1h = sum1h.add(amount);
            }
            if (age.compareTo(Duration.ofMinutes(1)) <= 0) {
                count1m++;
            }
        }

        final long approvedCount = prof.get(0) == null ? 0L : Long.parseLong((String) prof.get(0));
        final long sumCents = prof.get(1) == null ? 0L : Long.parseLong((String) prof.get(1));
        final BigDecimal avg = approvedCount == 0 ? BigDecimal.ZERO
                : BigDecimal.valueOf(sumCents, 2)
                .divide(BigDecimal.valueOf(approvedCount), 2, RoundingMode.HALF_EVEN);

        Stats.LastSeen lastSeen = null;
        if (prof.get(2) != null && prof.get(3) != null) {
            try {
                final var location = mapper.readValue((String) prof.get(2), GeoPoint.class);
                lastSeen = new Stats.LastSeen(location, Instant.ofEpochMilli(Long.parseLong((String) prof.get(3))));
            } catch (JsonProcessingException e) {
                log.warn("RedisStatsRepository invalid lastSeen location for origin={}: {}", attempt.origin(), e.getMessage());
            }
        }

        final var stats = new Stats(count1m, count1h, count24h, Money.of(sum1h), Money.of(sum24h),
                payees.size(), Money.of(avg), knownPayee, lastSeen);

        log.info("RedisStatsRepository loaded origin={} attemptId={} in {}µs stats={}",
                attempt.origin(), attempt.id(), (System.nanoTime() - start) / 1_000, stats);
        return stats;
    }

    @Override
    public void record(final Attempt attempt, final Assessment result) {
        log.debug("RedisStatsRepository record origin={} attemptId={} verdict={}",
                attempt.origin(), attempt.id(), result.verdict());

        final boolean approved = result.verdict() == Verdict.APPROVE;
        final Instant at = attempt.at();
        final BigDecimal amount = attempt.amount().amount();
        final long cents = amount.movePointRight(2).setScale(0, RoundingMode.HALF_EVEN).longValueExact();

        String locJson = "";
        if (approved && attempt.location() != null) {
            try {
                locJson = mapper.writeValueAsString(attempt.location());
            } catch (JsonProcessingException e) {
                log.warn("RedisStatsRepository could not serialize location for origin={}: {}", attempt.origin(), e.getMessage());
            }
        }

        final Long inserted = this.redisTemplate.execute(RECORD, keys(attempt.origin()),
                String.valueOf(at.minus(WINDOW).toEpochMilli()),
                attempt.id(),
                String.valueOf(at.toEpochMilli()),
                amount.toPlainString(),
                attempt.destination(),
                approved ? "1" : "0",
                String.valueOf(cents),
                locJson,
                String.valueOf(EVENTS_TTL.toMillis()),
                String.valueOf(PROFILE_TTL.toMillis()));

        if (Long.valueOf(0L).equals(inserted)) {
            log.debug("RedisStatsRepository attempt {} already recorded, ignoring (idempotent)", attempt.id());
        } else {
            log.debug("RedisStatsRepository recorded attempt {} approved={}", attempt.id(), approved);
        }
    }

    private static long toLong(final Object o) {
        return o instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(o));
    }
}
