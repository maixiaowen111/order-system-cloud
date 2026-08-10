package com.example.order.validate.handler;

import com.example.order.entity.Cart;
import com.example.order.feign.ProductFeignClient;
import com.example.order.validate.OrderValidateContext;
import com.example.order.validate.OrderValidateHandler;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 校验 2：商品存在且已上架（通过 Feign 调用 product-service）
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ProductStatusHandler extends OrderValidateHandler {

    private final ProductFeignClient productFeignClient;

    @Override
    protected void doValidate(OrderValidateContext ctx) {
        for (Cart cart : ctx.getCartList()) {
            try {
                Map<String, Object> result = productFeignClient.detail(cart.getProductId());
                Map<String, Object> data = (Map<String, Object>) result.get("data");
                if (data == null) {
                    ctx.addError("商品[" + cart.getProductId() + "]不存在或已下架");
                }
            } catch (Exception e) {
                log.error("校验商品失败，productId={}", cart.getProductId(), e);
                ctx.addError("商品服务不可用，请稍后重试");
            }
        }
    }
}
