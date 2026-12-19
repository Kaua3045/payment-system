package com.payment.system.infrastructure.idempotency;

import com.payment.system.domain.UnitTest;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

class CachedBodyRequestWrapperTest extends UnitTest {

    @Test
    void givenUnreadBody_whenIsFinished_thenReturnFalse() throws IOException {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setContent("hello".getBytes(StandardCharsets.UTF_8));

        CachedBodyRequestWrapper wrapper =
                new CachedBodyRequestWrapper(request);

        ServletInputStream inputStream = wrapper.getInputStream();

        Assertions.assertFalse(inputStream.isFinished());
    }

    @Test
    void givenFullyReadBody_whenIsFinished_thenReturnTrue() throws IOException {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setContent("hello".getBytes(StandardCharsets.UTF_8));

        CachedBodyRequestWrapper wrapper =
                new CachedBodyRequestWrapper(request);

        ServletInputStream inputStream = wrapper.getInputStream();

        inputStream.readAllBytes();

        Assertions.assertTrue(inputStream.isFinished());
    }

    @Test
    void givenBody_whenIsReady_thenReturnTrue() throws IOException {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setContent("hello".getBytes(StandardCharsets.UTF_8));

        CachedBodyRequestWrapper wrapper =
                new CachedBodyRequestWrapper(request);

        Assertions.assertTrue(wrapper.getInputStream().isReady());
    }

    @Test
    void givenBody_whenSetReadListener_thenThrowUnsupportedOperationException()
            throws IOException {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setContent("hello".getBytes(StandardCharsets.UTF_8));

        CachedBodyRequestWrapper wrapper =
                new CachedBodyRequestWrapper(request);

        ServletInputStream inputStream = wrapper.getInputStream();

        ReadListener listener = new ReadListener() {
            @Override
            public void onDataAvailable() {
            }

            @Override
            public void onAllDataRead() {
            }

            @Override
            public void onError(Throwable throwable) {
            }
        };

        Assertions.assertThrows(
                UnsupportedOperationException.class,
                () -> inputStream.setReadListener(listener)
        );
    }

    @Test
    void givenBodyWithDefaultEncoding_whenGetReader_thenUseUtf8()
            throws IOException {
        String body = "Olá, mundo!";

        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setContent(body.getBytes(StandardCharsets.UTF_8));

        CachedBodyRequestWrapper wrapper =
                new CachedBodyRequestWrapper(request);

        BufferedReader reader = wrapper.getReader();

        Assertions.assertEquals(body, reader.readLine());
    }

    @Test
    void givenBodyWithExplicitEncoding_whenGetReader_thenUseConfiguredCharset()
            throws IOException {
        String body = "Olá, mundo!";

        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setCharacterEncoding(StandardCharsets.UTF_16.name());
        request.setContent(body.getBytes(StandardCharsets.UTF_16));

        CachedBodyRequestWrapper wrapper =
                new CachedBodyRequestWrapper(request);

        BufferedReader reader = wrapper.getReader();

        Assertions.assertEquals(body, reader.readLine());
    }
}
