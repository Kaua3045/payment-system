package com.payment.system.infrastructure.gateways;

import com.payment.system.domain.UnitTest;
import com.payment.system.domain.frauds.GeoPoint;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StaticGeoLocationGatewayImplTest extends UnitTest {

    private StaticGeoLocationGatewayImpl gateway;

    @BeforeEach
    void setUp() {
        gateway = new StaticGeoLocationGatewayImpl();
    }

    @Test
    void shouldReturnLocationWhenIpIsKnown() {
        Optional<GeoPoint> result = gateway.getLocationByIp("192.0.2.10");

        assertTrue(result.isPresent());
        assertEquals(
                new GeoPoint(-23.5505, -46.6333, "BR"),
                result.get()
        );
    }

    @Test
    void shouldReturnEmptyWhenIpIsUnknown() {
        Optional<GeoPoint> result = gateway.getLocationByIp("8.8.8.8");

        assertTrue(result.isEmpty());
    }

    @Test
    void shouldReturnEmptyWhenIpIsNull() {
        Optional<GeoPoint> result = gateway.getLocationByIp(null);

        assertTrue(result.isEmpty());
    }

    @Test
    void shouldReturnCorrectLocationForAllConfiguredIps() {
        assertEquals(
                Optional.of(new GeoPoint(-23.5505, -46.6333, "BR")),
                gateway.getLocationByIp("192.0.2.10")
        );

        assertEquals(
                Optional.of(new GeoPoint(-30.0346, -51.2177, "BR")),
                gateway.getLocationByIp("192.0.2.11")
        );

        assertEquals(
                Optional.of(new GeoPoint(40.7128, -74.0060, "US")),
                gateway.getLocationByIp("198.51.100.10")
        );

        assertEquals(
                Optional.of(new GeoPoint(51.5072, -0.1276, "GB")),
                gateway.getLocationByIp("198.51.100.11")
        );

        assertEquals(
                Optional.of(new GeoPoint(48.8566, 2.3522, "FR")),
                gateway.getLocationByIp("203.0.113.10")
        );
    }
}
