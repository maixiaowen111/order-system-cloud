package com.example.order.config;

import com.example.common.interceptor.LoginInterceptor;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
@RequiredArgsConstructor
public class WebConfig implements WebMvcConfigurer {

    private final LoginInterceptor loginInterceptor;
    private final InternalKeyInterceptor internalKeyInterceptor;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        // 用户接口全部需要登录
        registry.addInterceptor(loginInterceptor)
                .addPathPatterns("/api/order/**", "/api/cart/**", "/api/message/**");
        // 内部运维接口只认服务凭证 X-Internal-Key（Outbox 死信人工重试），公网不可达
        registry.addInterceptor(internalKeyInterceptor)
                .addPathPatterns("/internal/**");
    }
}
