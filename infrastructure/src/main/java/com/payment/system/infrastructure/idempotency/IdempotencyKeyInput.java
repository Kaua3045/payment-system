package com.payment.system.infrastructure.idempotency;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.io.Serializable;
import java.util.Map;

public record IdempotencyKeyInput(int statusCode, String body, Map<String, String> headers) implements Serializable {

    @JsonCreator
    public IdempotencyKeyInput(
            @JsonProperty("status_code") final int statusCode,
            @JsonProperty("body") final String body,
            @JsonProperty("headers") Map<String, String> headers
    ) {
        this.statusCode = statusCode;
        this.body = body;
        this.headers = headers;
    }
}
