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
     *  必带 orderNo：它和 productId+操作 构成业务幂等键，Feign 重试/调度器补发不会双扣。
     *  参数校验在 Controller 收口：缺参/非数字/非正数一律 400（之前缺参是 NPE→500、
     *  "abc" 是 NumberFormatException→500、0/负数直接放行，全都没守住）。 */
    @PostMapping("/deduct")
    public Result<Map<String, Object>> deduct(@RequestBody Map<String, Object> body) {
        String orderNo = requireOrderNo(body);
        Long productId = requirePositiveLong(body, "productId");
        Integer quantity = requirePositiveInt(body, "quantity");
        java.math.BigDecimal price = stockService.deduct(orderNo, productId, quantity);
        return Result.success(Map.of("price", price));
    }

    /** 恢复库存 */
    @PostMapping("/restore")
    public Result<Void> restore(@RequestBody Map<String, Object> body) {
        String orderNo = requireOrderNo(body);
        Long productId = requirePositiveLong(body, "productId");
        Integer quantity = requirePositiveInt(body, "quantity");
        stockService.restore(orderNo, productId, quantity);
        return Result.success();
    }

    /** 查询库存 */
    @GetMapping("/{productId}")
    public Result<Integer> getStock(@PathVariable Long productId) {
        return Result.success(stockService.getStock(productId));
    }

    /** 幂等键 orderNo：必填非空白，且长度不超 32（t_stock_operation.order_no 是 varchar(32)，
     *  超长先于落库拒绝，避免 DB 报错而不是给出可读的 400） */
    private String requireOrderNo(Map<String, Object> body) {
        Object orderNo = body.get("orderNo");
        if (orderNo == null || orderNo.toString().isBlank()) {
            throw new BusinessException(400, "缺少幂等键 orderNo（库存操作必须带业务单号）");
        }
        String no = orderNo.toString();
        if (no.length() > 32) {
            throw new BusinessException(400, "orderNo 长度不能超过 32");
        }
        return no;
    }

    /** 长整型参数（productId）：缺参/非数字 → 400「格式错误」，非正数 → 400「必须为正数」 */
    private Long requirePositiveLong(Map<String, Object> body, String key) {
        Object value = body.get(key);
        if (value == null) {
            throw new BusinessException(400, "缺少参数 " + key);
        }
        long parsed;
        try {
            parsed = Long.parseLong(value.toString());
        } catch (NumberFormatException e) {
            throw new BusinessException(400, "参数 " + key + " 格式错误");
        }
        if (parsed <= 0) {
            throw new BusinessException(400, "参数 " + key + " 必须为正数");
        }
        return parsed;
    }

    /** 整型参数（quantity）：规则同 requirePositiveLong */
    private Integer requirePositiveInt(Map<String, Object> body, String key) {
        Object value = body.get(key);
        if (value == null) {
            throw new BusinessException(400, "缺少参数 " + key);
        }
        int parsed;
        try {
            parsed = Integer.parseInt(value.toString());
        } catch (NumberFormatException e) {
            throw new BusinessException(400, "参数 " + key + " 格式错误");
        }
        if (parsed <= 0) {
            throw new BusinessException(400, "参数 " + key + " 必须为正数");
        }
        return parsed;
    }
}
