package com.example.stock.service;

public interface StockService {
    /**
     * 扣减库存
     * @return 商品的当前价格（用于订单计算金额）
     */
    java.math.BigDecimal deduct(Long productId, Integer quantity);

    /** 恢复库存（取消订单时） */
    void restore(Long productId, Integer quantity);

    /** 查询当前库存 */
    Integer getStock(Long productId);
}
