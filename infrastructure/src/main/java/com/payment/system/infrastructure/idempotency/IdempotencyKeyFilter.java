package com.payment.system.infrastructure.idempotency;

import com.payment.system.application.wrapper.TracerWrapper;
import com.payment.system.infrastructure.configurations.xss.XSSRequestWrapper;
import com.payment.system.infrastructure.exceptions.*;
import com.payment.system.infrastructure.idempotency.gateways.IdempotencyKeyGateway;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.HandlerExecutionChain;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.util.ContentCachingResponseWrapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Component
public class IdempotencyKeyFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyKeyFilter.class);

    // UUID pattern with hyphens or without hyphens
    private static final Pattern UUID_PATTERN = Pattern.compile(
            "^(?:[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}|[0-9a-fA-F]{32})$"
    );

    // Not stored nor replayed in the response
    private static final Set<String> SKIPPED_HEADERS = Set.of(
            "content-length", "transfer-encoding", "connection", "date", "set-cookie",
            IdempotencyKey.IDEMPOTENCY_RESPONSE_HEADER.toLowerCase(Locale.ROOT));

    private final IdempotencyKeyGateway idempotencyKeyGateway;
    private final RequestMappingHandlerMapping requestMappingHandlerMapping;
    private final HandlerExceptionResolver resolver;
    private final TracerWrapper tracerWrapper;
    private final long lockTtlSeconds;

    public IdempotencyKeyFilter(
            final IdempotencyKeyGateway idempotencyKeyGateway,
            final RequestMappingHandlerMapping requestMappingHandlerMapping,
            final @Qualifier("handlerExceptionResolver") HandlerExceptionResolver resolver,
            final TracerWrapper tracerWrapper,
            final @Value("${idempotency.lock-ttl-seconds:60}") long lockTtlSeconds
    ) {
        this.idempotencyKeyGateway = Objects.requireNonNull(idempotencyKeyGateway);
        this.requestMappingHandlerMapping = Objects.requireNonNull(requestMappingHandlerMapping);
        this.resolver = Objects.requireNonNull(resolver);
        this.tracerWrapper = Objects.requireNonNull(tracerWrapper);
        this.lockTtlSeconds = lockTtlSeconds;
    }

    @Override
    protected void doFilterInternal(
            @NonNull final HttpServletRequest request,
            @NonNull final HttpServletResponse response,
            @NonNull final FilterChain filterChain
    ) {
        log.debug("Processing the idempotency key filter");
        final var sanitizedRequest = new XSSRequestWrapper(request);

        this.tracerWrapper.trace(
                "http.filter.idempotency_key_filter",
                span -> {
                    span.setAttribute("http.method", request.getMethod());
                    span.setAttribute("http.path", request.getRequestURI());
                    span.setAttribute("http.query", request.getQueryString());
                    span.setAttribute("http.remote_address", request.getRemoteAddr());
                    span.setAttribute("http.user_agent", request.getHeader("User-Agent"));

                    try {
                        final var aHandlerMethod = getHandlerMethod(sanitizedRequest);

                        if (aHandlerMethod == null || !isIdempotencyKeyAnnotated(aHandlerMethod)) {
                            filterChain.doFilter(sanitizedRequest, response);
                            return;
                        }

                        final var aOutcome = process(sanitizedRequest, response, filterChain, aHandlerMethod);
                        span.setAttribute("idempotency_outcome", aOutcome);
                    } catch (final Exception e) {
                        span.setAttribute("idempotency_error", e.getClass().getSimpleName());
                        resolver.resolveException(sanitizedRequest, response, null, e);
                    }
                });
    }

    private String process(
            final HttpServletRequest request,
            final HttpServletResponse response,
            final FilterChain filterChain,
            final HandlerMethod handlerMethod
    ) throws Exception {
        if (!isSupportedMethod(request)) {
            throw new IdempotencyKeyUnsupportedMethodException(request.getMethod());
        }

        final var aAnnotation = annotationOf(handlerMethod);
        final var aKey = normalizeKey(request.getHeader(IdempotencyKey.IDEMPOTENCY_KEY_HEADER));
        request.setAttribute(IdempotencyKey.NORMALIZED_KEY_ATTRIBUTE, aKey);

        final var aCachedRequest = new CachedBodyRequestWrapper(request);
        final var aScopedKey = scope(request, aKey);
        final var aFingerprint = fingerprint(aCachedRequest);

        var aAcquired = this.idempotencyKeyGateway.tryAcquire(aScopedKey, aFingerprint, this.lockTtlSeconds);

        if (!aAcquired) {
            final var aExisting = this.idempotencyKeyGateway.find(aScopedKey);

            if (aExisting.isPresent()) {
                replayOrReject(aExisting.get(), aFingerprint, response);
                return "replayed";
            }

            // Key expired or released between the two calls: try to acquire again
            aAcquired = this.idempotencyKeyGateway.tryAcquire(aScopedKey, aFingerprint, this.lockTtlSeconds);
            if (!aAcquired) {
                throw new IdempotencyKeyInProgressException();
            }
        }

        var aSettled = false;
        try {
            final var aResponseWrapper = new ContentCachingResponseWrapper(response);
            filterChain.doFilter(aCachedRequest, aResponseWrapper);

            final var aStatus = aResponseWrapper.getStatus();
            final var aBodyBytes = aResponseWrapper.getContentAsByteArray(); // before copyBodyToResponse
            final var aHeaders = headersOf(aResponseWrapper);
            aResponseWrapper.copyBodyToResponse();

            if (isDefinitive(aStatus)) {
                final var aInput = new IdempotencyKeyInput(
                        aStatus, new String(aBodyBytes, StandardCharsets.UTF_8), aHeaders);

                this.idempotencyKeyGateway.complete(
                        aScopedKey, aFingerprint, aInput, aAnnotation.ttl(), aAnnotation.timeUnit());
            } else {
                // 5xx, 408 and 429 are transient failures: the client retry needs to reprocess
                this.idempotencyKeyGateway.release(aScopedKey);
            }
            aSettled = true;
        } finally {
            if (!aSettled) {
                this.idempotencyKeyGateway.release(aScopedKey); // exception during processing: release the lock for retry
            }
        }

        return "processed";
    }

    private void replayOrReject(
            final IdempotencyKeyDTO record,
            final String fingerprint,
            final HttpServletResponse response
    ) throws IOException {
        if (record.fingerprint() != null && !record.fingerprint().equals(fingerprint)) {
            throw new IdempotencyKeyReusedException();
        }
        if (record.state() == IdempotencyKeyDTO.State.IN_PROGRESS) {
            throw new IdempotencyKeyInProgressException();
        }

        response.setStatus(record.statusCode());
        record.headers().forEach((name, value) -> {
            if (!SKIPPED_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
                response.addHeader(name, value);
            }
        });
        response.addHeader(IdempotencyKey.IDEMPOTENCY_RESPONSE_HEADER, "true");
        response.getOutputStream().write(record.body().getBytes(StandardCharsets.UTF_8));
    }

    private static boolean isDefinitive(final int status) {
        return status < 500 && status != 408 && status != 429;
    }

    private static Map<String, String> headersOf(final ContentCachingResponseWrapper wrapper) {
        return wrapper.getHeaderNames().stream()
                .filter(name -> !SKIPPED_HEADERS.contains(name.toLowerCase(Locale.ROOT)))
                .collect(Collectors.toMap(name -> name, wrapper::getHeader, (v1, v2) -> v1));
    }

    private static String normalizeKey(final String header) {
        if (!StringUtils.hasText(header)) {
            throw new IdempotencyKeyRequiredException();
        }
        final var aTrimmed = header.trim();
        if (!UUID_PATTERN.matcher(aTrimmed).matches()) {
            throw new IdempotencyKeyInvalidException();
        }
        return aTrimmed.toLowerCase(Locale.ROOT); // ensure consistent storage and comparison
    }

    // scope by user: a key from one client never replays the response of another
    private static String scope(final HttpServletRequest request, final String key) {
        final var aPrincipal = request.getUserPrincipal() != null ? request.getUserPrincipal().getName() : "anon";
        return aPrincipal.concat(":").concat(key);
    }

    // method, path and body: the same UUID with another request becomes 422
    private static String fingerprint(final CachedBodyRequestWrapper request) {
        try {
            final var aDigest = MessageDigest.getInstance("SHA-256");
            final var aTarget = request.getMethod() + "\n" + request.getRequestURI() + "?" + request.getQueryString() + "\n";
            aDigest.update(aTarget.getBytes(StandardCharsets.UTF_8));
            aDigest.update(request.body());
            return HexFormat.of().formatHex(aDigest.digest());
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static IdempotencyKey annotationOf(final HandlerMethod handlerMethod) {
        final var aAnnotation = handlerMethod.getMethodAnnotation(IdempotencyKey.class);
        if (aAnnotation == null || aAnnotation.ttl() <= 0) {
            throw new IllegalStateException("@IdempotencyKey ttl must be greater than zero on " + handlerMethod);
        }
        return aAnnotation;
    }

    private HandlerMethod getHandlerMethod(final HttpServletRequest request) {
        final HandlerExecutionChain handlerChain;
        try {
            handlerChain = this.requestMappingHandlerMapping.getHandler(request);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        if (handlerChain != null && handlerChain.getHandler() instanceof HandlerMethod) {
            return (HandlerMethod) handlerChain.getHandler();
        }
        return null;
    }

    private boolean isIdempotencyKeyAnnotated(final HandlerMethod handlerMethod) {
        return handlerMethod.getMethod().isAnnotationPresent(IdempotencyKey.class)
                && handlerMethod.getBeanType().isAnnotationPresent(RestController.class);
    }

    private boolean isSupportedMethod(final HttpServletRequest request) {
        return request.getMethod().equals("POST") ||
                request.getMethod().equals("PATCH") ||
                request.getMethod().equals("PUT");
    }
}
