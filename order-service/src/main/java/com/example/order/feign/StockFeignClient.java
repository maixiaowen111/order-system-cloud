package com.example.order.feign;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 库存服务 Feign 客户端
 *
 * OpenFeign 原理：
 *   你定义一个接口，Feign 在运行时自动生成实现类（动态代理），
 *   实现类里就是发 HTTP 请求到 stock-service
 *
 * 你在代码里写：stockFeignClient.deduct(productId, quantity)
 * Feign 实际做：  POST http://stock-service/api/stock/deduct {productId, quantity}
 *
 * 为什么用 Map 而不是 DTO？
 *   跨服务共享 DTO 会引入耦合。用 Map 或者各服务定义各自的 DTO
 *   简单场景用 Map，复杂场景每个服务定义自己的请求/响应对象
 */
@FeignClient(name = "stock-service")
public interface StockFeignClient {

    @PostMapping("/api/stock/deduct")
    Map<String, Object> deduct(@RequestBody Map<String, Object> body);

    @PostMapping("/api/stock/restore")
    Map<String, Object> restore(@RequestBody Map<String, Object> body);
}
