package com.example.stock.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

/**
 * 库存服务内部接口鉴权 —— 只认服务凭证 X-Internal-Key，不认用户 Token。
 *
 * 为什么换掉 LoginInterceptor：
 *   扣/还库存是 order-service 通过 Feign 调的内部操作，不是用户行为。
 *   之前 /api/stock/** 挂在 LoginInterceptor 下，网关又公开路由了 /api/stock/**，
 *   于是"任何登录用户 + 猜对路径"就能自己扣/还库存——身份混用了。
 *   现在内部接口只认服务密钥（只有 order-service 的 Feign 会带），
 *   用户 Token 再有效也进不来，职责分离。
 */
@Slf4j
@Component
public class InternalKeyInterceptor implements HandlerInterceptor {

    /** 与 order-service 的 FeignConfig 同钥（同一个 INTERNAL_API_KEY 环境变量注入） */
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
