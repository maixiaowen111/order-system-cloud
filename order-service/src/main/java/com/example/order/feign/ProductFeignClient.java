package com.example.order.feign;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 商品服务 Feign 客户端
 *
 * order-service 需要通过 product-service 获取商品信息
 * 不能直接查 t_product 表——表归 product-service 管
 */
@FeignClient(name = "product-service")
public interface ProductFeignClient {

    @GetMapping("/api/product/{id}")
    Map<String, Object> detail(@PathVariable("id") Long id);
}
