package com.example.order.config;

import feign.RequestInterceptor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Feign 配置 — 解决服务间调用 Token 丢失问题
 *
 * 问题：用户请求 → Gateway → order-service（有 Token）
 *      order-service → Feign → stock-service（没有 Token！）
 *      stock-service 拦截器拿不到 Token → 401
 *
 * 解决：Feign 发请求前，从当前请求上下文拿到 Authorization Header，
 *      原样复制到 Feign 请求里
 */
@Configuration
public class FeignConfig {

    @Bean
    public RequestInterceptor requestInterceptor() {
        return template -> {
            ServletRequestAttributes attrs =
                    (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
            if (attrs != null) {
                String token = attrs.getRequest().getHeader("Authorization");
                if (token != null) {
                    template.header("Authorization", token);
                }
            }
        };
    }
}
