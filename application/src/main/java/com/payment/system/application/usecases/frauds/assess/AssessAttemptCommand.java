package com.payment.system.application.usecases.frauds.assess;

import com.payment.system.domain.frauds.Channel;
import com.payment.system.domain.frauds.ChannelDetails;
import com.payment.system.domain.frauds.RequestContext;
import com.payment.system.domain.valueobjects.Money;

import java.time.Instant;

public record AssessAttemptCommand(
        String idempotencyKey,
        String origin,
        String destination,
        Money amount,
        Instant destinationCreatedAt,
        ChannelDetails details,
        RequestContext context
) {

    public Channel channel() {
        return this.details().channel();
    }
}
