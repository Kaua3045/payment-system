package com.payment.system.application.gateways;

import com.payment.system.domain.frauds.GeoPoint;

import java.util.Optional;

public interface GeoLocationGateway {

    Optional<GeoPoint> getLocationByIp(String ip);
}
