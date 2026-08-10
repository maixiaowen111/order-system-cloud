package com.example.order.config;

import com.example.order.validate.OrderValidateHandler;
import com.example.order.validate.handler.CartNotEmptyHandler;
import com.example.order.validate.handler.ProductStatusHandler;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 组装校验链
 *
 * 校验顺序：购物车不为空 → 商品存在且上架
 * 要加新校验？加一个 Handler 类，在这里链进去就行。
 */
@Configuration
@RequiredArgsConstructor
public class OrderValidateConfig {

    private final CartNotEmptyHandler cartNotEmptyHandler;
    private final ProductStatusHandler productStatusHandler;

    @Bean
    public OrderValidateHandler orderValidateChain() {
        // 链：cartNotEmpty → productStatus
        cartNotEmptyHandler.setNext(productStatusHandler);
        return cartNotEmptyHandler;
    }
}
