package com.example.product.config;

import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
@RequiredArgsConstructor
public class WebConfig implements WebMvcConfigurer {

    private final ProductAuthInterceptor productAuthInterceptor;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        // 整个 /api/product/** 只挂 ProductAuthInterceptor：
        // 它自己按「方法 + 路径」区分公开 GET（page / {数字id}）与需要登录的请求，
        // 需要登录的委托 LoginInterceptor 校验 Token、填充 UserContext。
        // 不再用 addPathPatterns/excludePathPatterns 按路径列清单——路径模式区分不了 HTTP 方法，
        // 之前把 PUT /api/product/{id} 挡在拦截器外（UserContext 空 → 管理员也 403）。
        registry.addInterceptor(productAuthInterceptor)
                .addPathPatterns("/api/product/**");
    }
}
