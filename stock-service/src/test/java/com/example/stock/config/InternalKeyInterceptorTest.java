package com.example.stock.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 库存内部接口鉴权的验证：只认服务凭证 X-Internal-Key，不认用户 Token。
 *   带对密钥 → 放行；不带/带错 → 403。
 *   修复前 /api/stock/** 走用户登录校验，任何登录用户都能经网关调扣/还库存接口。
 */
class InternalKeyInterceptorTest {

    private static final String KEY = "order-system-cloud-internal-key-2026";

    private final InternalKeyInterceptor interceptor = new InternalKeyInterceptor(KEY);

    @Test
    void 正确的服务密钥_放行() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("X-Internal-Key", KEY);
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertThat(interceptor.preHandle(request, response, new Object())).isTrue();
    }

    @Test
    void 不带密钥_403() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertThat(interceptor.preHandle(request, response, new Object())).isFalse();
        assertThat(response.getStatus()).isEqualTo(403);
    }

    @Test
    void 带错密钥_403() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("X-Internal-Key", "wrong-key");
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertThat(interceptor.preHandle(request, response, new Object())).isFalse();
        assertThat(response.getStatus()).isEqualTo(403);
    }
}
