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

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        // 订单 + 购物车全部需要登录
        registry.addInterceptor(loginInterceptor)
                .addPathPatterns("/api/order/**", "/api/cart/**", "/api/message/**");
    }
}
