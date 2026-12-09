package com.qymusic.filter;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.util.DigestUtils;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ApiAuthFilterTest {

    private static final String SALT = "test-salt";
    private static final String VERSION = "102";

    private ApiAuthFilter filter;
    private MockHttpServletResponse response;

    @BeforeEach
    void setUp() {
        filter = new ApiAuthFilter();
        response = new MockHttpServletResponse();
        ReflectionTestUtils.setField(filter, "SALT", SALT);
        ReflectionTestUtils.setField(filter, "profile", "prod");
        ReflectionTestUtils.setField(filter, "minVersionCode", 0L);
    }

    @Test
    void missingHeadersReturnsUnauthorizedWithoutCallingController() throws Exception {
        MockHttpServletRequest request = request("/search");
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertEquals(401, response.getStatus());
        assertTrue(response.getContentAsString().contains("缺少请求认证信息"));
        assertNull(chain.getRequest());
    }

    @Test
    void malformedTimestampReturnsUnauthorized() throws Exception {
        MockHttpServletRequest request = request("/search");
        request.addHeader("Sign", "invalid");
        request.addHeader("Timestamp", "not-a-number");
        request.addHeader("Version", VERSION);

        filter.doFilter(request, response, new MockFilterChain());

        assertEquals(401, response.getStatus());
        assertTrue(response.getContentAsString().contains("请求时间戳无效"));
    }

    @Test
    void staleTimestampReturnsUnauthorized() throws Exception {
        long timestamp = System.currentTimeMillis() - 11_000L;
        MockHttpServletRequest request = signedRequest("/search", timestamp);

        filter.doFilter(request, response, new MockFilterChain());

        assertEquals(401, response.getStatus());
        assertTrue(response.getContentAsString().contains("请求时间戳已过期"));
    }

    @Test
    void validSignatureContinuesFilterChain() throws Exception {
        MockHttpServletRequest request = signedRequest("/search", System.currentTimeMillis());
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertEquals(200, response.getStatus());
        assertEquals(request, chain.getRequest());
    }

    private MockHttpServletRequest request(String uri) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", uri);
        request.setRequestURI(uri);
        return request;
    }

    private MockHttpServletRequest signedRequest(String uri, long timestamp) {
        MockHttpServletRequest request = request(uri);
        String timestampValue = Long.toString(timestamp);
        request.addHeader("Timestamp", timestampValue);
        request.addHeader("Version", VERSION);
        request.addHeader(
                "Sign",
                DigestUtils.md5DigestAsHex(
                        (SALT + timestampValue + VERSION).getBytes(StandardCharsets.UTF_8)
                )
        );
        return request;
    }
}
