package com.example.order.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

/**
 * 订单服务内部接口鉴权 —— 只认服务凭证 X-Internal-Key，不认用户 Token。
 *
 * 与 stock-service 的 InternalKeyInterceptor 同思路：内部运维/服务间接口（/internal/**）
 * 不对公网开放（网关没有路由、也没有 discovery locator 兜底），只允许持同一
 * INTERNAL_API_KEY 的受信任服务调用。当前用途：Outbox 死信人工重试入口。
 */
@Slf4j
@Component
public class InternalKeyInterceptor implements HandlerInterceptor {

    /** 与 stock-service / FeignConfig 同钥（同一个 INTERNAL_API_KEY 环境变量注入） */
    private final String internalKey;

    public InternalKeyInterceptor(@Value("${internal-api.key:order-system-cloud-internal-key-2026}")
                                  String internalKey) {
        this.internalKey = internalKey;
    }

    @Override
    public boolean preHandle(HttpServletRequest request,
                             HttpServletResponse response,
                             Object handler) throws Exception {
        String key = request.getHeader("X-Internal-Key");
        if (internalKey.equals(key)) {
            return true;
        }
        log.warn("内部接口被无凭证访问，uri={}, key={}", request.getRequestURI(), key);
        response.setStatus(403);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"code\":403,\"message\":\"仅限内部服务调用\",\"data\":null}");
        return false;
    }
}
