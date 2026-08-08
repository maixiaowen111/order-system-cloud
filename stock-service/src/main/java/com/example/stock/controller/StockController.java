package com.example.stock.controller;

import com.example.common.Result;
import com.example.stock.service.StockService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/stock")
@RequiredArgsConstructor
public class StockController {

    private final StockService stockService;

    /** 扣减库存（内部调用，order-service 通过 OpenFeign 调） */
    @PostMapping("/deduct")
    public Result<Map<String, Object>> deduct(@RequestBody Map<String, Object> body) {
        Long productId = Long.valueOf(body.get("productId").toString());
        Integer quantity = Integer.valueOf(body.get("quantity").toString());
        java.math.BigDecimal price = stockService.deduct(productId, quantity);
        return Result.success(Map.of("price", price));
    }

    /** 恢复库存 */
    @PostMapping("/restore")
    public Result<Void> restore(@RequestBody Map<String, Object> body) {
        Long productId = Long.valueOf(body.get("productId").toString());
        Integer quantity = Integer.valueOf(body.get("quantity").toString());
        stockService.restore(productId, quantity);
        return Result.success();
    }

    /** 查询库存 */
    @GetMapping("/{productId}")
    public Result<Integer> getStock(@PathVariable Long productId) {
        return Result.success(stockService.getStock(productId));
    }
}
