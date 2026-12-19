package com.payment.system.infrastructure.idempotency;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.Map;

@JsonIgnoreProperties(ignoreUnknown = true)
public record IdempotencyKeyDTO(
        int statusCode,
        String body,
        Map<String, String> headers,
        State state,
        String fingerprint
) {
    public enum State {IN_PROGRESS, COMPLETED}

    public IdempotencyKeyDTO {
        body = body == null ? "" : body;
        headers = headers == null ? Map.of() : headers;
        // entradas gravadas antes desta versão não têm estado: o marcador antigo tinha status 0
        state = state != null ? state : (statusCode == 0 ? State.IN_PROGRESS : State.COMPLETED);
    }
}