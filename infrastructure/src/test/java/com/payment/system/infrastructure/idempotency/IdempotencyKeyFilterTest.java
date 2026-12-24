package com.payment.system.infrastructure.idempotency;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.payment.system.IntegrationTest;
import com.payment.system.application.wrapper.TracerWrapper;
import com.payment.system.domain.utils.IdentifierUtils;
import com.payment.system.infrastructure.configurations.SecurityConfig;
import com.payment.system.infrastructure.configurations.authentication.AuthenticatedUser;
import com.payment.system.infrastructure.exceptions.IdempotencyKeyInProgressException;
import com.payment.system.infrastructure.exceptions.IdempotencyKeyReusedException;
import com.payment.system.infrastructure.idempotency.gateways.IdempotencyKeyGateway;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.HandlerExecutionChain;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.util.ContentCachingResponseWrapper;

import java.lang.reflect.InvocationTargetException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static com.payment.system.ApiTest.admin;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@IntegrationTest
@AutoConfigureMockMvc
@Import(SecurityConfig.class)
public class IdempotencyKeyFilterTest {

    private static final String BASE_URL = "/test/idempotency-key-helper";

    private static final String SUCCESS_URL = BASE_URL + "/success";

    private static final String IDEMPOTENCY_HEADER = "x-idempotency-key";

    private static final String IDEMPOTENCY_RESPONSE_HEADER = "x-idempotency-response";

    @Autowired
    private ObjectMapper mapper;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private IdempotencyKeyGateway idempotencyKeyGateway;

    @Autowired
    private TracerWrapper tracerWrapper;

    private String newIdempotencyKey() {
        return UUID.randomUUID().toString();
    }

    protected MockHttpServletRequestBuilder postRequest(
            final String key,
            final IdempotencyKeyBodyTest body
    ) throws Exception {
        return postRequest(key, body, IdentifierUtils.generateNewId());
    }

    protected MockHttpServletRequestBuilder postRequest(
            final String key,
            final IdempotencyKeyBodyTest body,
            final String userId
    ) throws Exception {
        final var request = MockMvcRequestBuilders.post(BASE_URL + "/success")
                .accept(MediaType.APPLICATION_JSON)
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(body))
                .with(admin(userId));

        if (key != null) {
            request.header(IDEMPOTENCY_HEADER, key);
        }

        return request;
    }

    private MockHttpServletRequest newFilterRequest(final String key) {
        final var request = new MockHttpServletRequest();

        request.setMethod("POST");
        request.setRequestURI(SUCCESS_URL);
        request.setServletPath(SUCCESS_URL);
        request.setContentType(MediaType.APPLICATION_JSON_VALUE);
        request.setContent("{\"id\":\"test\"}".getBytes());

        request.addHeader(IDEMPOTENCY_HEADER, key);

        return request;
    }

    private IdempotencyKeyFilter newFilter(
            final IdempotencyKeyGateway gateway,
            final RequestMappingHandlerMapping handlerMapping,
            final HandlerExceptionResolver resolver
    ) {
        return new IdempotencyKeyFilter(
                gateway,
                handlerMapping,
                resolver,
                tracerWrapper,
                60
        );
    }

    private Object invokePrivateStatic(
            final String methodName,
            final Class<?>[] parameterTypes,
            final Object... arguments
    ) throws Exception {
        final var method = IdempotencyKeyFilter.class.getDeclaredMethod(
                methodName,
                parameterTypes
        );

        method.setAccessible(true);

        return method.invoke(null, arguments);
    }

    private HandlerMethod testHandlerMethod() throws NoSuchMethodException {
        return new HandlerMethod(
                new IdempotencyKeyHelperControllerTest(),
                IdempotencyKeyHelperControllerTest.class.getMethod("testMethod")
        );
    }

    @Test
    void givenAValidPostMethodWithNewIdempotencyKey_whenCallEndpoint_thenReturnSuccess()
            throws Exception {
        final var id = IdentifierUtils.generateNewIdWithoutHyphen();
        final var key = newIdempotencyKey();
        final var body = new IdempotencyKeyBodyTest(id);

        mvc.perform(postRequest(key, body))
                .andExpect(status().isCreated())
                .andExpect(header()
                        .string("Location", BASE_URL + "/" + id))
                .andExpect(jsonPath("$.id")
                        .value(id));

        Assertions.assertTrue(idempotencyKeyGateway.find(key).isEmpty());
    }

    @Test
    void givenAValidPostMethodWithXSS_whenCallEndpoint_thenReturnSanitizedResponse()
            throws Exception {
        final var key = newIdempotencyKey();
        final var body = new IdempotencyKeyBodyTest("<script>alert('xss')</script>");

        mvc.perform(postRequest(key, body))
                .andExpect(status().isCreated())
                .andExpect(header()
                        .string("Location",
                                BASE_URL + "/&lt;script&gt;alert(&#39;xss&#39;)&lt;/script&gt;"))
                .andExpect(jsonPath("$.id")
                        .value("&lt;script&gt;alert(&#39;xss&#39;)&lt;/script&gt;"));
    }

    @Test
    void givenACompletedIdempotencyKey_whenCallEndpointAgain_thenReplayPreviousResponse()
            throws Exception {
        final var id = IdentifierUtils.generateNewIdWithoutHyphen();
        final var key = newIdempotencyKey();
        final var userId = IdentifierUtils.generateNewId();
        final var body = new IdempotencyKeyBodyTest(id);

        mvc.perform(postRequest(key, body, userId))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(id));

        mvc.perform(postRequest(key, body, userId))
                .andExpect(status().isCreated())
                .andExpect(header().string(IDEMPOTENCY_RESPONSE_HEADER, "true"))
                .andExpect(header().string("Location", BASE_URL + "/" + id))
                .andExpect(jsonPath("$.id").value(id));
    }

    @Test
    void givenAnExistingIdempotencyKeyWithDifferentBody_whenCallEndpoint_thenReturnError()
            throws Exception {
        final var key = newIdempotencyKey();
        final var userId = IdentifierUtils.generateNewId();

        mvc.perform(postRequest(key, new IdempotencyKeyBodyTest("first-request"), userId))
                .andExpect(status().isCreated());

        mvc.perform(postRequest(key, new IdempotencyKeyBodyTest("different-request"), userId))
                .andExpect(status().isUnprocessableEntity());
    }

    @Test
    void givenAnExistingIdempotencyKeyWithDifferentHttpMethod_whenCallEndpoint_thenReturnError()
            throws Exception {
        final var key = newIdempotencyKey();
        final var id = IdentifierUtils.generateNewIdWithoutHyphen();
        final var userId = IdentifierUtils.generateNewId();
        final var body = new IdempotencyKeyBodyTest(id);

        mvc.perform(postRequest(key, body, userId))
                .andExpect(status().isCreated());

        final var patchRequest = MockMvcRequestBuilders.patch(BASE_URL + "/patch/" + id)
                .accept(MediaType.APPLICATION_JSON)
                .contentType(MediaType.APPLICATION_JSON)
                .header(IDEMPOTENCY_HEADER, key)
                .content(mapper.writeValueAsString(body))
                .with(admin(userId));

        mvc.perform(patchRequest)
                .andExpect(status().isUnprocessableEntity());
    }

    @Test
    void givenAValidPostMethodWithoutIdempotencyKey_whenCallEndpoint_thenReturnError()
            throws Exception {
        final var body = new IdempotencyKeyBodyTest(
                IdentifierUtils.generateNewIdWithoutHyphen()
        );

        mvc.perform(postRequest(null, body))
                .andExpect(status()
                        .isUnprocessableEntity())
                .andExpect(jsonPath("$.message")
                        .value("Idempotency key required and the required header is 'x-idempotency-key'"));
    }

    @Test
    void givenAValidPostMethodWithInvalidIdempotencyKey_whenCallEndpoint_thenReturnError()
            throws Exception {
        final var body = new IdempotencyKeyBodyTest(
                IdentifierUtils.generateNewIdWithoutHyphen()
        );

        mvc.perform(postRequest("invalid-key", body))
                .andExpect(status()
                        .isBadRequest());
    }

    @Test
    void givenAValidPostMethodWithUppercaseIdempotencyKey_whenCallEndpoint_thenReturnSuccess()
            throws Exception {
        final var id = IdentifierUtils.generateNewIdWithoutHyphen();
        final var key = newIdempotencyKey().toUpperCase();
        final var userId = IdentifierUtils.generateNewId();
        final var body = new IdempotencyKeyBodyTest(id);

        mvc.perform(postRequest(key, body, userId))
                .andExpect(status().isCreated());

        mvc.perform(postRequest(key.toLowerCase(), body, userId))
                .andExpect(status().isCreated())
                .andExpect(header().string(IDEMPOTENCY_RESPONSE_HEADER, "true"));
    }

    @Test
    void givenAValidGetMethodWithoutIdempotencyKeyAnnotation_whenCallEndpoint_thenReturnSuccess()
            throws Exception {
        final var id = IdentifierUtils.generateNewIdWithoutHyphen();

        mvc.perform(MockMvcRequestBuilders.get(BASE_URL + "/" + id)
                        .accept(MediaType.APPLICATION_JSON)
                        .with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id")
                        .value(id));
    }

    @Test
    void givenAValidPatchMethodWithNewIdempotencyKey_whenCallEndpoint_thenReturnSuccess()
            throws Exception {
        final var id = IdentifierUtils.generateNewIdWithoutHyphen();

        final var request = MockMvcRequestBuilders.patch(BASE_URL + "/patch/" + id)
                .accept(MediaType.APPLICATION_JSON)
                .contentType(MediaType.APPLICATION_JSON)
                .header(IDEMPOTENCY_HEADER, newIdempotencyKey())
                .content(mapper.writeValueAsString(new IdempotencyKeyBodyTest(id)))
                .with(admin());

        mvc.perform(request)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id")
                        .value(id));
    }

    @Test
    void givenAValidPutMethodWithNewIdempotencyKey_whenCallEndpoint_thenReturnSuccess()
            throws Exception {
        final var id = IdentifierUtils.generateNewIdWithoutHyphen();

        final var request = MockMvcRequestBuilders.put(
                        BASE_URL + "/put/idempotency/" + id)
                .accept(MediaType.APPLICATION_JSON)
                .contentType(MediaType.APPLICATION_JSON)
                .header(IDEMPOTENCY_HEADER, newIdempotencyKey())
                .content(mapper.writeValueAsString(new IdempotencyKeyBodyTest(id)))
                .with(admin());

        mvc.perform(request)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id")
                        .value(id));
    }

    @Test
    void givenASupportedPutMethodWithoutIdempotencyKeyAnnotation_whenCallEndpoint_thenReturnSuccess()
            throws Exception {
        final var id = IdentifierUtils.generateNewIdWithoutHyphen();

        final var request = MockMvcRequestBuilders.put(BASE_URL + "/put/" + id)
                .accept(MediaType.APPLICATION_JSON)
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(new IdempotencyKeyBodyTest(id)))
                .with(admin());

        mvc.perform(request)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id")
                        .value(id));
    }

    @Test
    void givenAValidPutMethodWithoutIdempotencyKey_whenCallEndpoint_thenReturnError()
            throws Exception {
        final var id = IdentifierUtils.generateNewIdWithoutHyphen();

        final var request = MockMvcRequestBuilders.put(
                        BASE_URL + "/put/idempotency/" + id)
                .accept(MediaType.APPLICATION_JSON)
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(new IdempotencyKeyBodyTest(id)))
                .with(admin());

        mvc.perform(request)
                .andExpect(status()
                        .isUnprocessableEntity())
                .andExpect(jsonPath("$.message")
                        .value("Idempotency key required and the required header is 'x-idempotency-key'"));
    }

    @Test
    void givenAnInvalidGetMethodWithIdempotencyKeyAnnotation_whenCallEndpoint_thenReturnError()
            throws Exception {
        final var id = IdentifierUtils.generateNewIdWithoutHyphen();

        mvc.perform(MockMvcRequestBuilders.get(BASE_URL + "/get/" + id)
                        .accept(MediaType.APPLICATION_JSON)
                        .with(admin()))
                .andExpect(status()
                        .isMethodNotAllowed())
                .andExpect(jsonPath("$.message")
                        .value("Idempotency key is not supported for this method: GET"));
    }

    @Test
    void givenAValidIdempotencyKey_whenCallEndpoint_thenSameKeyShouldBeScopedToUser()
            throws Exception {
        final var id = IdentifierUtils.generateNewIdWithoutHyphen();
        final var key = newIdempotencyKey();
        final var userId = IdentifierUtils.generateNewId();
        final var body = new IdempotencyKeyBodyTest(id);

        mvc.perform(postRequest(key, body).with(admin(userId)))
                .andExpect(status().isCreated());

        mvc.perform(postRequest(key, body).with(admin(userId)))
                .andExpect(status().isCreated())
                .andExpect(header().string(IDEMPOTENCY_RESPONSE_HEADER, "true"));
    }

    @Test
    void givenSameUserAndSameIdempotencyKey_whenCallEndpoint_thenReplayResponse()
            throws Exception {
        final var id = IdentifierUtils.generateNewIdWithoutHyphen();
        final var key = newIdempotencyKey();
        final var userId = IdentifierUtils.generateNewId();
        final var body = new IdempotencyKeyBodyTest(id);

        mvc.perform(postRequest(key, body, userId))
                .andExpect(status().isCreated());

        mvc.perform(postRequest(key, body, userId))
                .andExpect(status().isCreated())
                .andExpect(header().string(IDEMPOTENCY_RESPONSE_HEADER, "true"));
    }

    @Test
    void givenDifferentUsersWithSameIdempotencyKey_whenCallEndpoint_thenProcessBothRequests()
            throws Exception {
        final var id = IdentifierUtils.generateNewIdWithoutHyphen();
        final var key = newIdempotencyKey();
        final var body = new IdempotencyKeyBodyTest(id);

        final var firstUser = IdentifierUtils.generateNewId();
        final var secondUser = IdentifierUtils.generateNewId();

        mvc.perform(postRequest(key, body, firstUser))
                .andExpect(status().isCreated())
                .andExpect(header().doesNotExist(IDEMPOTENCY_RESPONSE_HEADER));

        mvc.perform(postRequest(key, body, secondUser))
                .andExpect(status().isCreated())
                .andExpect(header().doesNotExist(IDEMPOTENCY_RESPONSE_HEADER));
    }

    @Test
    void givenAValidPostMethod_whenCallEndpoint_thenResponseShouldBeReplayable()
            throws Exception {
        final var id = IdentifierUtils.generateNewIdWithoutHyphen();
        final var key = newIdempotencyKey();
        final var userId = IdentifierUtils.generateNewId();
        final var body = new IdempotencyKeyBodyTest(id);

        mvc.perform(postRequest(key, body, userId))
                .andExpect(status().isCreated());

        final var replay = mvc.perform(postRequest(key, body, userId))
                .andReturn()
                .getResponse();

        Assertions.assertEquals(201, replay.getStatus());
        Assertions.assertEquals("true", replay.getHeader(IDEMPOTENCY_RESPONSE_HEADER));
        Assertions.assertTrue(replay.getContentAsString().contains(id));
    }

    @Test
    void testOnHandlerMethodThrows() throws Exception {
        final var request = Mockito.mock(HttpServletRequest.class);
        final var response = Mockito.mock(HttpServletResponse.class);
        final var filterChain = Mockito.mock(FilterChain.class);

        final var resolver = Mockito.mock(HandlerExceptionResolver.class);
        final var handlerMapping = Mockito.mock(RequestMappingHandlerMapping.class);

        final var filter = new IdempotencyKeyFilter(
                idempotencyKeyGateway,
                handlerMapping,
                resolver,
                tracerWrapper,
                60
        );

        Mockito.when(handlerMapping.getHandler(Mockito.any()))
                .thenThrow(new RuntimeException("test"));

        filter.doFilterInternal(request, response, filterChain);

        verify(resolver, Mockito.times(1))
                .resolveException(Mockito.any(), Mockito.any(), Mockito.isNull(), Mockito.any());
    }

    @Test
    void testOnHandlerMethodReturnsNull() throws Exception {
        final var request = Mockito.mock(HttpServletRequest.class);
        final var response = Mockito.mock(HttpServletResponse.class);
        final var filterChain = Mockito.mock(FilterChain.class);

        final var resolver = Mockito.mock(HandlerExceptionResolver.class);
        final var handlerMapping = Mockito.mock(RequestMappingHandlerMapping.class);

        final var filter = new IdempotencyKeyFilter(
                idempotencyKeyGateway,
                handlerMapping,
                resolver,
                tracerWrapper,
                60
        );

        when(handlerMapping.getHandler(request)).thenReturn(null);

        Assertions.assertDoesNotThrow(() ->
                filter.doFilterInternal(request, response, filterChain));

        verify(filterChain).doFilter(Mockito.any(), Mockito.eq(response));
    }

    @Test
    void testOnHandlerMethodReturnsHandlerExecutionChainButNotHandlerMethod() throws Exception {
        final var request = mock(HttpServletRequest.class);
        final var resolver = mock(HandlerExceptionResolver.class);
        final var handlerMapping = mock(RequestMappingHandlerMapping.class);

        final var filter = new IdempotencyKeyFilter(
                idempotencyKeyGateway,
                handlerMapping,
                resolver,
                tracerWrapper,
                60
        );

        final var handlerChain = new HandlerExecutionChain(new Object());

        when(handlerMapping.getHandler(request)).thenReturn(handlerChain);

        final var method = IdempotencyKeyFilter.class.getDeclaredMethod(
                "getHandlerMethod",
                HttpServletRequest.class
        );

        method.setAccessible(true);

        Assertions.assertNull(method.invoke(filter, request));
    }

    @Test
    void testOnHandlerMethodReturnsValidHandlerMethod() throws Exception {
        final var request = mock(HttpServletRequest.class);
        final var resolver = mock(HandlerExceptionResolver.class);
        final var handlerMapping = mock(RequestMappingHandlerMapping.class);

        final class TestController {
            public void testMethod() {
            }
        }

        final var controller = new TestController();
        final var handlerMethod = new HandlerMethod(
                controller,
                TestController.class.getMethod("testMethod")
        );

        when(handlerMapping.getHandler(Mockito.any()))
                .thenReturn(new HandlerExecutionChain(handlerMethod));

        final var filter = new IdempotencyKeyFilter(
                idempotencyKeyGateway,
                handlerMapping,
                resolver,
                tracerWrapper,
                60
        );

        final var method = IdempotencyKeyFilter.class.getDeclaredMethod(
                "getHandlerMethod",
                HttpServletRequest.class
        );

        method.setAccessible(true);

        Assertions.assertEquals(handlerMethod, method.invoke(filter, request));
    }

    @Test
    void shouldReturnTrueWhenMethodAndClassAreAnnotated() throws NoSuchMethodException {
        @RestController
        class TestController {
            @IdempotencyKey
            public void testMethod() {
            }
        }

        final var method = TestController.class.getMethod("testMethod");
        final var handlerMethod = new HandlerMethod(new TestController(), method);

        Assertions.assertTrue(invokeIsIdempotencyKeyAnnotated(handlerMethod));
    }

    @Test
    void shouldReturnFalseWhenMethodIsAnnotatedButClassIsNot() throws NoSuchMethodException {
        class TestController {
            @IdempotencyKey
            public void testMethod() {
            }
        }

        final var method = TestController.class.getMethod("testMethod");
        final var handlerMethod = new HandlerMethod(new TestController(), method);

        Assertions.assertFalse(invokeIsIdempotencyKeyAnnotated(handlerMethod));
    }

    @Test
    void shouldReturnFalseWhenMethodIsNotAnnotatedButClassIs() throws NoSuchMethodException {
        @RestController
        class TestController {
            public void testMethod() {
            }
        }

        final var method = TestController.class.getMethod("testMethod");
        final var handlerMethod = new HandlerMethod(new TestController(), method);

        Assertions.assertFalse(invokeIsIdempotencyKeyAnnotated(handlerMethod));
    }

    @Test
    void shouldReturnFalseWhenNeitherMethodNorClassAreAnnotated() throws NoSuchMethodException {
        class TestController {
            public void testMethod() {
            }
        }

        final var method = TestController.class.getMethod("testMethod");
        final var handlerMethod = new HandlerMethod(new TestController(), method);

        Assertions.assertFalse(invokeIsIdempotencyKeyAnnotated(handlerMethod));
    }

    @Test
    void givenAnExceptionDuringFilterChain_whenProcessRequest_thenReleaseIdempotencyKey()
            throws Exception {
        final var key = newIdempotencyKey();

        @RestController
        class TestController {
            @IdempotencyKey
            public void testMethod() {
            }
        }

        final var controller = new TestController();
        final var handlerMethod = new HandlerMethod(
                controller,
                TestController.class.getMethod("testMethod")
        );

        final var handlerMapping = mock(RequestMappingHandlerMapping.class);
        final var resolver = mock(HandlerExceptionResolver.class);
        final var gateway = mock(IdempotencyKeyGateway.class);
        final var filterChain = mock(FilterChain.class);

        when(handlerMapping.getHandler(Mockito.any(HttpServletRequest.class)))
                .thenReturn(new HandlerExecutionChain(handlerMethod));

        when(gateway.tryAcquire(eq("anon:" + key), anyString(), anyLong()))
                .thenReturn(true);

        doThrow(new ServletException("Controller failure"))
                .when(filterChain)
                .doFilter(Mockito.any(), Mockito.any());

        final var filter = new IdempotencyKeyFilter(
                gateway,
                handlerMapping,
                resolver,
                tracerWrapper,
                60
        );

        final var request = new MockHttpServletRequest();
        request.setMethod("POST");
        request.setRequestURI(BASE_URL + "/success");
        request.setServletPath(BASE_URL + "/success");
        request.addHeader(IDEMPOTENCY_HEADER, key);
        request.setContentType(MediaType.APPLICATION_JSON_VALUE);
        request.setContent("{}".getBytes());

        final var response = new MockHttpServletResponse();

        filter.doFilterInternal(request, response, filterChain);

        verify(gateway).tryAcquire(eq("anon:" + key), anyString(), anyLong());
        verify(gateway).release("anon:" + key);
        verify(gateway, never()).complete(
                Mockito.anyString(),
                Mockito.anyString(),
                Mockito.any(),
                anyLong(),
                Mockito.any()
        );

        verify(resolver).resolveException(
                Mockito.any(HttpServletRequest.class),
                Mockito.any(HttpServletResponse.class),
                Mockito.isNull(),
                Mockito.any(Exception.class)
        );
    }

    @Test
    void givenAnExceptionWhenGettingHandler_thenResolveException()
            throws Exception {
        final var request = mock(HttpServletRequest.class);
        final var response = mock(HttpServletResponse.class);
        final var filterChain = mock(FilterChain.class);

        final var resolver = mock(HandlerExceptionResolver.class);
        final var handlerMapping = mock(RequestMappingHandlerMapping.class);

        when(handlerMapping.getHandler(Mockito.any(HttpServletRequest.class)))
                .thenThrow(new RuntimeException("Handler mapping failure"));

        final var filter = new IdempotencyKeyFilter(
                idempotencyKeyGateway,
                handlerMapping,
                resolver,
                tracerWrapper,
                60
        );

        filter.doFilterInternal(request, response, filterChain);

        verify(resolver).resolveException(
                Mockito.any(HttpServletRequest.class),
                eq(response),
                Mockito.isNull(),
                Mockito.any(Exception.class)
        );

        verify(filterChain, never()).doFilter(Mockito.any(), Mockito.any());
    }

    @Test
    void givenLockCannotBeAcquiredTwice_whenProcessRequest_thenResolveInProgressException()
            throws Exception {
        final var key = newIdempotencyKey();
        final var scopedKey = "anon:" + key;

        final var gateway = mock(IdempotencyKeyGateway.class);
        final var handlerMapping = mock(RequestMappingHandlerMapping.class);
        final var resolver = mock(HandlerExceptionResolver.class);
        final var filterChain = mock(FilterChain.class);

        when(handlerMapping.getHandler(Mockito.any(HttpServletRequest.class)))
                .thenReturn(new HandlerExecutionChain(testHandlerMethod()));

        when(gateway.tryAcquire(eq(scopedKey), anyString(), anyLong()))
                .thenReturn(false, false);

        when(gateway.find(scopedKey))
                .thenReturn(Optional.empty());

        final var filter = newFilter(gateway, handlerMapping, resolver);

        final var request = newFilterRequest(key);
        final var response = new MockHttpServletResponse();

        filter.doFilterInternal(request, response, filterChain);

        verify(gateway, times(2)).tryAcquire(
                eq(scopedKey),
                anyString(),
                anyLong()
        );

        verify(gateway).find(scopedKey);

        verify(gateway, never()).complete(
                anyString(),
                anyString(),
                Mockito.any(),
                anyLong(),
                Mockito.any()
        );

        verify(filterChain, never()).doFilter(Mockito.any(), Mockito.any());

        verify(resolver).resolveException(
                Mockito.any(HttpServletRequest.class),
                eq(response),
                Mockito.isNull(),
                Mockito.argThat(exception ->
                        exception.getCause() != null
                                || exception instanceof IdempotencyKeyInProgressException
                )
        );
    }

    @Test
    void givenHttpStatus_whenCheckIsDefinitive_thenReturnExpectedResult()
            throws Exception {
        Assertions.assertTrue((Boolean) invokePrivateStatic(
                "isDefinitive",
                new Class<?>[]{int.class},
                200
        ));

        Assertions.assertTrue((Boolean) invokePrivateStatic(
                "isDefinitive",
                new Class<?>[]{int.class},
                400
        ));

        Assertions.assertTrue((Boolean) invokePrivateStatic(
                "isDefinitive",
                new Class<?>[]{int.class},
                499
        ));

        Assertions.assertFalse((Boolean) invokePrivateStatic(
                "isDefinitive",
                new Class<?>[]{int.class},
                408
        ));

        Assertions.assertFalse((Boolean) invokePrivateStatic(
                "isDefinitive",
                new Class<?>[]{int.class},
                429
        ));

        Assertions.assertFalse((Boolean) invokePrivateStatic(
                "isDefinitive",
                new Class<?>[]{int.class},
                500
        ));
    }

    @Test
    void givenTransientHttpStatus_whenProcessRequest_thenReleaseIdempotencyKey()
            throws Exception {
        assertTransientStatusReleased(408);
        assertTransientStatusReleased(429);
        assertTransientStatusReleased(500);
    }

    @Test
    void givenCompletedRecordWithNullFingerprint_whenReplay_thenReturnStoredResponse()
            throws Exception {
        final var record = new IdempotencyKeyDTO(
                201,
                "{\"id\":\"123\"}",
                Map.of(
                        "Content-Type", "application/json",
                        "X-Custom-Header", "value"
                ),
                IdempotencyKeyDTO.State.COMPLETED,
                null
        );

        final var response = new MockHttpServletResponse();

        final var filter = new IdempotencyKeyFilter(
                idempotencyKeyGateway,
                mock(RequestMappingHandlerMapping.class),
                mock(HandlerExceptionResolver.class),
                tracerWrapper,
                60
        );

        final var method = IdempotencyKeyFilter.class.getDeclaredMethod(
                "replayOrReject",
                IdempotencyKeyDTO.class,
                String.class,
                HttpServletResponse.class
        );

        method.setAccessible(true);

        method.invoke(
                filter,
                record,
                "current-fingerprint",
                response
        );

        Assertions.assertEquals(201, response.getStatus());
        Assertions.assertEquals(
                "true",
                response.getHeader(IDEMPOTENCY_RESPONSE_HEADER)
        );
        Assertions.assertEquals(
                "value",
                response.getHeader("X-Custom-Header")
        );
        Assertions.assertEquals(
                "{\"id\":\"123\"}",
                response.getContentAsString()
        );
    }

    @Test
    void givenDifferentFingerprint_whenReplay_thenThrowIdempotencyKeyReusedException()
            throws Exception {
        final var record = new IdempotencyKeyDTO(
                201,
                "{}",
                Map.of(),
                IdempotencyKeyDTO.State.COMPLETED,
                "stored-fingerprint"
        );

        final var response = new MockHttpServletResponse();

        final var filter = new IdempotencyKeyFilter(
                idempotencyKeyGateway,
                mock(RequestMappingHandlerMapping.class),
                mock(HandlerExceptionResolver.class),
                tracerWrapper,
                60
        );

        final var method = IdempotencyKeyFilter.class.getDeclaredMethod(
                "replayOrReject",
                IdempotencyKeyDTO.class,
                String.class,
                HttpServletResponse.class
        );

        method.setAccessible(true);

        final var exception = Assertions.assertThrows(
                InvocationTargetException.class,
                () -> method.invoke(
                        filter,
                        record,
                        "different-fingerprint",
                        response
                )
        );

        Assertions.assertInstanceOf(
                IdempotencyKeyReusedException.class,
                exception.getCause()
        );
    }

    @Test
    void givenInProgressRecord_whenReplay_thenThrowIdempotencyKeyInProgressException()
            throws Exception {
        final var record = new IdempotencyKeyDTO(
                0,
                "",
                Map.of(),
                IdempotencyKeyDTO.State.IN_PROGRESS,
                "same-fingerprint"
        );

        final var response = new MockHttpServletResponse();

        final var filter = new IdempotencyKeyFilter(
                idempotencyKeyGateway,
                mock(RequestMappingHandlerMapping.class),
                mock(HandlerExceptionResolver.class),
                tracerWrapper,
                60
        );

        final var method = IdempotencyKeyFilter.class.getDeclaredMethod(
                "replayOrReject",
                IdempotencyKeyDTO.class,
                String.class,
                HttpServletResponse.class
        );

        method.setAccessible(true);

        final var exception = Assertions.assertThrows(
                InvocationTargetException.class,
                () -> method.invoke(
                        filter, // Não use null aqui.
                        record,
                        "same-fingerprint",
                        response
                )
        );

        Assertions.assertInstanceOf(
                IdempotencyKeyInProgressException.class,
                exception.getCause()
        );
    }

    @Test
    void givenResponseWithAllowedAndSkippedHeaders_whenExtractHeaders_thenExcludeSkippedHeaders()
            throws Exception {
        final var originalResponse = new MockHttpServletResponse();
        final var wrapper = new ContentCachingResponseWrapper(originalResponse);

        wrapper.setHeader("Content-Type", "application/json");
        wrapper.setHeader("X-Custom-Header", "custom-value");
        wrapper.setHeader("Connection", "keep-alive");

        @SuppressWarnings("unchecked") final Map<String, String> headers = (Map<String, String>) invokePrivateStatic(
                "headersOf",
                new Class<?>[]{ContentCachingResponseWrapper.class},
                wrapper
        );

        Assertions.assertEquals("application/json", headers.get("Content-Type"));
        Assertions.assertEquals("custom-value", headers.get("X-Custom-Header"));
        Assertions.assertFalse(headers.containsKey("Connection"));
    }

    @Test
    void givenAnnotationWithZeroTtl_whenGetAnnotation_thenThrowIllegalStateException()
            throws Exception {
        final var controller = new IdempotencyKeyHelperControllerTest();

        final var handlerMethod = new HandlerMethod(
                controller,
                IdempotencyKeyHelperControllerTest.class.getMethod("invalidTtlMethod")
        );

        final var method = IdempotencyKeyFilter.class.getDeclaredMethod(
                "annotationOf",
                HandlerMethod.class
        );

        method.setAccessible(true);

        final var exception = Assertions.assertThrows(
                InvocationTargetException.class,
                () -> method.invoke(null, handlerMethod)
        );

        Assertions.assertInstanceOf(
                IllegalStateException.class,
                exception.getCause()
        );

        Assertions.assertTrue(
                exception.getCause().getMessage().contains("ttl must be greater than zero")
        );
    }

    @Test
    void givenSha256AlgorithmUnavailable_whenCalculateFingerprint_thenThrowIllegalStateException()
            throws Exception {
        final var method = IdempotencyKeyFilter.class.getDeclaredMethod(
                "fingerprint",
                CachedBodyRequestWrapper.class
        );

        method.setAccessible(true);

        try (final var mockedMessageDigest = Mockito.mockStatic(MessageDigest.class)) {
            mockedMessageDigest
                    .when(() -> MessageDigest.getInstance("SHA-256"))
                    .thenThrow(new NoSuchAlgorithmException("SHA-256 unavailable"));

            final var exception = Assertions.assertThrows(
                    InvocationTargetException.class,
                    () -> method.invoke(null, (Object) null)
            );

            Assertions.assertInstanceOf(
                    IllegalStateException.class,
                    exception.getCause()
            );

            Assertions.assertInstanceOf(
                    NoSuchAlgorithmException.class,
                    exception.getCause().getCause()
            );
        }
    }

    private void assertTransientStatusReleased(final int status)
            throws Exception {
        final var key = newIdempotencyKey();
        final var scopedKey = "anon:" + key;

        final var gateway = mock(IdempotencyKeyGateway.class);
        final var handlerMapping = mock(RequestMappingHandlerMapping.class);
        final var resolver = mock(HandlerExceptionResolver.class);
        final var filterChain = mock(FilterChain.class);

        when(handlerMapping.getHandler(Mockito.any(HttpServletRequest.class)))
                .thenReturn(new HandlerExecutionChain(testHandlerMethod()));

        when(gateway.tryAcquire(eq(scopedKey), anyString(), anyLong()))
                .thenReturn(true);

        doAnswer(invocation -> {
            final HttpServletResponse response = invocation.getArgument(1);
            response.setStatus(status);
            return null;
        }).when(filterChain).doFilter(Mockito.any(), Mockito.any());

        final var filter = newFilter(gateway, handlerMapping, resolver);

        filter.doFilterInternal(
                newFilterRequest(key),
                new MockHttpServletResponse(),
                filterChain
        );

        verify(gateway).release(scopedKey);

        verify(gateway, never()).complete(
                anyString(),
                anyString(),
                Mockito.any(),
                anyLong(),
                Mockito.any()
        );
    }

    private boolean invokeIsIdempotencyKeyAnnotated(final HandlerMethod handlerMethod) {
        final var filter = new IdempotencyKeyFilter(
                idempotencyKeyGateway,
                mock(RequestMappingHandlerMapping.class),
                mock(HandlerExceptionResolver.class),
                tracerWrapper,
                60
        );

        return Boolean.TRUE.equals(
                ReflectionTestUtils.invokeMethod(
                        filter,
                        "isIdempotencyKeyAnnotated",
                        handlerMethod
                )
        );
    }

    private RequestPostProcessor authenticatedUser() {
        return request -> {
            var user = new AuthenticatedUser(
                    "0a108bd9-ed80-493b-b35a-4ae1c2c4a572"
            );

            var authentication = new UsernamePasswordAuthenticationToken(
                    user,
                    null,
                    List.of()
            );

            SecurityContextHolder.getContext().setAuthentication(authentication);

            return request;
        };
    }
}
