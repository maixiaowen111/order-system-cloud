package com.example.order.config;

import com.example.common.context.UserContext;
import feign.Request;
import feign.RequestInterceptor;
import feign.RequestTemplate;
import feign.RetryableException;
import feign.Retryer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.Collection;
import java.util.Collections;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Feign 服务间鉴权分离的验证（纯单元，不启动 Spring）：
 *   - X-Internal-Key 服务凭证始终携带（证明调用方是受信任的服务）
 *   - 当前请求有用户 → 带 X-User-Id（供下游归属校验/审计）；没有 → 不带
 *   - 上游有 X-Trace-Id → 透传（全链路日志关联）
 *   - 用户 Authorization 不再透传——内部服务间的调用不用用户令牌，防止身份混用
 */
class FeignConfigTest {

    private final RequestInterceptor interceptor =
            new FeignConfig("order-system-cloud-internal-key-2026").requestInterceptor();

    @AfterEach
    void clearUserContext() {
        UserContext.clear();
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void alwaysSendsServiceCredential() {
        RequestTemplate template = new RequestTemplate();
        interceptor.apply(template);

        assertThat(first(template.headers().get("X-Internal-Key")))
                .isEqualTo("order-system-cloud-internal-key-2026");
    }

    @Test
    void sendsUserIdWhenRequestHasUser() {
        UserContext.set(42L, "alice", "USER");

        RequestTemplate template = new RequestTemplate();
        interceptor.apply(template);

        assertThat(first(template.headers().get("X-User-Id"))).isEqualTo("42");
    }

    @Test
    void doesNotSendUserIdWithoutUser() {
        // 定时任务/MQ 消费线程没有用户上下文 → 不是"匿名用户"，而是"无用户"，不带 X-User-Id
        RequestTemplate template = new RequestTemplate();
        interceptor.apply(template);

        assertThat(template.headers()).doesNotContainKey("X-User-Id");
    }

    @Test
    void forwardsTraceIdWhenPresent() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("X-Trace-Id", "trace-abc-123");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));

        RequestTemplate template = new RequestTemplate();
        interceptor.apply(template);

        assertThat(first(template.headers().get("X-Trace-Id"))).isEqualTo("trace-abc-123");
    }

    @Test
    void doesNotForwardUserAuthorization() {
        // 关键安全点：用户 Token 只在客户端→网关→order-service 这一段用，
        // 服务间调用绝不透传用户 Authorization（防止身份混用/令牌在内部放大风险）
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer user-token-should-not-leak");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));

        RequestTemplate template = new RequestTemplate();
        interceptor.apply(template);

        assertThat(template.headers()).doesNotContainKey("Authorization");
    }

    // ---------- 服务间调用超时重试（配合 stock-service 幂等键，重试安全） ----------

    @Test
    void feignRetryer_失败先退避重试_超过上限才抛给调用方() {
        Retryer retryer = new FeignConfig("order-system-cloud-internal-key-2026").feignRetryer();
        // FeignException 校验 request 不能为 null，构造一个占位请求
        Request request = Request.create(Request.HttpMethod.GET, "http://stock-service",
                Collections.emptyMap(), new byte[0], null);
        RetryableException timeout =
                new RetryableException(503, "read timeout", Request.HttpMethod.GET, null, request);

        // 前两次失败：退避后继续重试，不立刻抛给业务（调用方还能再发一次）
        retryer.continueOrPropagate(timeout);
        retryer.continueOrPropagate(timeout);

        // 第三次失败：超过 maxAttempts=3 → 把异常抛给调用方，绝不无限重试
        assertThatThrownBy(() -> retryer.continueOrPropagate(timeout))
                .isSameAs(timeout);
    }


    private String first(Collection<String> values) {
        return values.iterator().next();
    }
}
