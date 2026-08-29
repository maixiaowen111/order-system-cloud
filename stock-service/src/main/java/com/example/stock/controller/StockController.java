package com.example.stock.controller;

import com.example.common.Result;
import com.example.common.exception.BusinessException;
import com.example.stock.service.StockService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/stock")
@RequiredArgsConstructor
public class StockController {

    private final StockService stockService;

    /** 扣减库存（内部调用，order-service 通过 OpenFeign 调）。
     *  必带 orderNo：它和 productId+操作 构成业务幂等键，Feign 重试/调度器补发不会双扣。 */
    @PostMapping("/deduct")
    public Result<Map<String, Object>> deduct(@RequestBody Map<String, Object> body) {
        String orderNo = requireOrderNo(body);
        Long productId = Long.valueOf(body.get("productId").toString());
        Integer quantity = Integer.valueOf(body.get("quantity").toString());
        java.math.BigDecimal price = stockService.deduct(orderNo, productId, quantity);
        return Result.success(Map.of("price", price));
    }

    /** 恢复库存 */
    @PostMapping("/restore")
    public Result<Void> restore(@RequestBody Map<String, Object> body) {
        String orderNo = requireOrderNo(body);
        Long productId = Long.valueOf(body.get("productId").toString());
        Integer quantity = Integer.valueOf(body.get("quantity").toString());
        stockService.restore(orderNo, productId, quantity);
        return Result.success();
    }

    /** 查询库存 */
    @GetMapping("/{productId}")
    public Result<Integer> getStock(@PathVariable Long productId) {
        return Result.success(stockService.getStock(productId));
    }

    private String requireOrderNo(Map<String, Object> body) {
        Object orderNo = body.get("orderNo");
        if (orderNo == null || orderNo.toString().isBlank()) {
            throw new BusinessException(400, "缺少幂等键 orderNo（库存操作必须带业务单号）");
        }
        return orderNo.toString();
    }
}
