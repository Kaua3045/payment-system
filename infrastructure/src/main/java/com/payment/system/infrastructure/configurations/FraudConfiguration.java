package com.payment.system.infrastructure.configurations;

import com.payment.system.application.gateways.FraudGateway;
import com.payment.system.application.gateways.GeoLocationGateway;
import com.payment.system.application.repositories.StatsRepository;
import com.payment.system.application.wrapper.Metrics;
import com.payment.system.application.wrapper.TracerWrapper;
import com.payment.system.domain.frauds.rules.BlockList;
import com.payment.system.infrastructure.configurations.json.Json;
import com.payment.system.infrastructure.configurations.properties.FraudSettings;
import com.payment.system.infrastructure.frauds.blocklist.InMemoryBlockList;
import com.payment.system.infrastructure.frauds.blocklist.JdbcBlockListSource;
import com.payment.system.infrastructure.frauds.blocklist.RefreshingBlockList;
import com.payment.system.infrastructure.frauds.stats.InMemoryStatsRepository;
import com.payment.system.infrastructure.frauds.stats.RedisStatsRepository;
import com.payment.system.infrastructure.gateways.fraud.FraudGatewayImpl;
import com.payment.system.infrastructure.gateways.StaticGeoLocationGatewayImpl;
import com.payment.system.infrastructure.gateways.fraud.MockedFraudGatewayImpl;
import com.payment.system.infrastructure.jdbc.DatabaseClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.RedisTemplate;

import java.io.IOException;
import java.time.Duration;

@Configuration
public class FraudConfiguration {

    private static final Logger logger = LoggerFactory.getLogger(FraudConfiguration.class);

    @Bean
    @ConfigurationProperties("fraud")
    public FraudSettings fraudSettings() {
        return new FraudSettings();
    }

    @Bean
    @ConditionalOnProperty(
            prefix = "fraud",
            name = "stats-repository-type",
            havingValue = "IN_MEMORY",
            matchIfMissing = true
    )
    public StatsRepository inMemoryStatsRepository() {
        return new InMemoryStatsRepository();
    }

    @Bean
    @ConditionalOnProperty(
            prefix = "fraud",
            name = "stats-repository-type",
            havingValue = "REDIS"
    )
    public StatsRepository redisStatsRepository(@Qualifier("statsRedisTemplate") final RedisTemplate<String, String> redis) {
        return new RedisStatsRepository(redis, Json.mapper());
    }

    @Bean
    @ConditionalOnProperty(
            prefix = "fraud",
            name = "block-list-type",
            havingValue = "IN_MEMORY",
            matchIfMissing = true
    )
    public BlockList inMemoryBlockList() {
        return new InMemoryBlockList();
    }

    @Bean
    @ConditionalOnProperty(
            prefix = "fraud",
            name = "block-list-type",
            havingValue = "JDBC"
    )
    public BlockList jdbcBlockList(
            DatabaseClient databaseClient,
            FraudSettings settings
    ) {
        return new RefreshingBlockList(
                new JdbcBlockListSource(databaseClient),
                Duration.ofSeconds(settings.getBlockListRefreshIntervalSeconds()),
                e -> logger.warn("Failed to refresh fraud blocklist", e)
        );
    }

    @Bean
    @ConditionalOnProperty(
            prefix = "fraud",
            name = "geo-location-provider",
            havingValue = "static",
            matchIfMissing = true
    )
    public GeoLocationGateway staticGeoLocationGateway() {
        return new StaticGeoLocationGatewayImpl();
    }

    @Bean(destroyMethod = "close")
    public FraudModule fraudModule(FraudSettings settings, BlockList blockList, StatsRepository statsRepository, GeoLocationGateway geoLocationGateway, Metrics metrics, TracerWrapper tracer) throws IOException {
        return FraudModule.create(settings, blockList, statsRepository, geoLocationGateway, metrics, tracer);
    }

    @Bean
    @ConditionalOnProperty(
            prefix = "fraud.mocked-gateway",
            name = "enabled",
            havingValue = "true"
    )
    public FraudGateway mockedFraudGateway(
            @Value("${fraud.mocked-gateway.base-latency-ms}") long baseLatencyMillis,
            @Value("${fraud.mocked-gateway.manual-review-rate}") double manualReviewRate
    ) {
        return new MockedFraudGatewayImpl(baseLatencyMillis, manualReviewRate);
    }

    @Bean
    @ConditionalOnProperty(
            prefix = "fraud.mocked-gateway",
            name = "enabled",
            havingValue = "false",
            matchIfMissing = true
    )
    public FraudGateway fraudGateway(FraudModule module, FraudSettings settings) {
        return new FraudGatewayImpl(module, settings.getFailOpenBelow());
    }
}
