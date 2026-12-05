package com.payment.system.infrastructure.gateways;

import com.payment.system.application.gateways.GeoLocationGateway;
import com.payment.system.domain.frauds.GeoPoint;

import java.util.Map;
import java.util.Optional;

public class StaticGeoLocationGatewayImpl implements GeoLocationGateway {

    private static final Map<String, GeoPoint> LOCATIONS = Map.of(
            "192.0.2.10", new GeoPoint(-23.5505, -46.6333, "BR"),
            "192.0.2.11", new GeoPoint(-30.0346, -51.2177, "BR"),
            "198.51.100.10", new GeoPoint(40.7128, -74.0060, "US"),
            "198.51.100.11", new GeoPoint(51.5072, -0.1276, "GB"),
            "203.0.113.10", new GeoPoint(48.8566, 2.3522, "FR")
    );

    @Override
    public Optional<GeoPoint> getLocationByIp(String ip) {
        if (ip == null) {
            return Optional.empty();
        }

        return Optional.ofNullable(LOCATIONS.get(ip));
    }
}
