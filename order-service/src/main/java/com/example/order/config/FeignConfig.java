package com.example.order.config;

import com.example.common.context.UserContext;
import feign.RequestInterceptor;
import feign.Retryer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Feign 配置 — 服务间调用的三种身份/凭证分离
 *
 * 之前的问题：把用户的 Authorization Token 原样透传给下游。
 *   ① 身份混用——下游（stock-service）以为这是用户直连，任何登录用户都能调内部扣库存接口；
 *   ② 用户令牌在内部服务间流转，泄露面变大。
 *
 * 现在区分三件事：
 *   1. 服务凭证  X-Internal-Key  → 证明"调用方是受信任的服务"，下游内部接口只认它
 *   2. 用户身份  X-User-Id       → 当前请求是谁在操作，下游做归属校验/审计
 *   3. 链路追踪  X-Trace-Id      → 日志贯穿全链路，定位问题不用跳多个服务
 * 不再转发用户 Authorization——内部调用不需要也不该用用户令牌。
 */
@Configuration
public class FeignConfig {

    private final String internalKey;

    /**
     * 服务凭证，与 stock-service 的 internal-api.key 同钥（同一 INTERNAL_API_KEY 注入）。
     * 用构造器注入而非字段，方便单元测试直接传值。
     */
    public FeignConfig(@Value("${internal-api.key:order-system-cloud-internal-key-2026}")
                       String internalKey) {
        this.internalKey = internalKey;
    }

    @Bean
    public RequestInterceptor requestInterceptor() {
        return template -> {
            // 1. 服务凭证：始终带上（不管有没有用户请求，Feign 调用方都是本服务）
            template.header("X-Internal-Key", internalKey);

            // 2. 链路追踪：上游有 X-Trace-Id 就往下游传
            ServletRequestAttributes attrs =
                    (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
            if (attrs != null) {
                String traceId = attrs.getRequest().getHeader("X-Trace-Id");
                if (traceId != null) {
                    template.header("X-Trace-Id", traceId);
                }
            }

            // 3. 用户身份（若当前请求有用户）：供下游做归属校验/审计
            //    定时任务/MQ 消费线程没有用户上下文 → 不带 X-User-Id，是"无用户"而非"匿名用户"
            if (UserContext.getUserId() != null) {
                template.header("X-User-Id", String.valueOf(UserContext.getUserId()));
            }
        };
    }

    /**
     * 服务间调用超时重试：连接超时/读超时等可重试异常最多重试到 maxAttempts 次。
     * 之前默认是 Retryer.NEVER_RETRY——超时直接抛给业务，远程扣库存/恢复一旦超时，
     * 如果请求其实已生效，业务层重试又可能双扣。现在配合 stock-service 的幂等键
     * （orderNo+productId+operation），重试安全：第二次命中直接回放，不双扣/双还。
     */
    @Bean
    public Retryer feignRetryer() {
        return new Retryer.Default(100, 1000, 3);   // 起始100ms，上限1s，最多3次尝试
    }
}
