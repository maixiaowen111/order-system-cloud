package com.example.stock.config;

import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
@RequiredArgsConstructor
public class WebConfig implements WebMvcConfigurer {

    private final InternalKeyInterceptor internalKeyInterceptor;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        // 库存是内部服务：只认服务凭证 X-Internal-Key，不认用户 Token
        registry.addInterceptor(internalKeyInterceptor)
                .addPathPatterns("/api/stock/**");
    }
}
