package com.example.order.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 订单服务内部接口鉴权（/internal/**，Outbox 死信人工重试入口）：
 *   只认服务凭证 X-Internal-Key；用户 Token 再有效、公网直连也进不来。
 *   网关不路由 /internal/** 且关了 discovery locator，这里验证服务凭证这最后一道闸。
 */
class InternalKeyInterceptorTest {

    private static final String INTERNAL_KEY = "order-system-cloud-internal-key-2026";

    private final InternalKeyInterceptor interceptor = new InternalKeyInterceptor(INTERNAL_KEY);

    private MockHttpServletResponse call(String key) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/internal/outbox/1/requeue");
        if (key != null) {
            request.addHeader("X-Internal-Key", key);
        }
        MockHttpServletResponse response = new MockHttpServletResponse();
        interceptor.preHandle(request, response, new Object());
        return response;
    }

    @Test
    void 持服务凭证_放行() throws Exception {
        MockHttpServletResponse response = call(INTERNAL_KEY);
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    void 不带凭证_403() throws Exception {
        MockHttpServletResponse response = call(null);
        assertThat(response.getStatus()).isEqualTo(403);
    }

    @Test
    void 凭证错误_403() throws Exception {
        MockHttpServletResponse response = call("wrong-key");
        assertThat(response.getStatus()).isEqualTo(403);
    }
}
